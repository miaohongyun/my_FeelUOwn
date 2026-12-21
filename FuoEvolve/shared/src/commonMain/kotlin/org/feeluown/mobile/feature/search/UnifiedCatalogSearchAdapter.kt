package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException

private const val UNIFIED_SEARCH_TIMEOUT_MILLIS = 12_000L

/**
 * 既有 [MusicTrack] 到统一曲库候选的适配器。
 *
 * 能力声明由调用方（组合根或 [SourceCapabilityRegistry]）显式提供，不根据返回结果猜测
 * 播放能力；缺少能力声明的来源按保守声明处理，不会被视为可播放。
 */
object CatalogTrackAdapter {
    fun fromMusicTrack(
        track: MusicTrack,
        capability: SourceCapabilityDeclaration,
        providerOrder: Int = 0,
        trustTier: SourceTrustTier = SourceTrustTier.OTHER_AUTHORIZED,
        quality: QualityEvidence = QualityEvidence(),
        officialExternalUrl: String? = null,
    ): CatalogTrackCandidate {
        val providerId = capability.providerId.ifBlank { track.providerId ?: "unknown" }
        val fullTrack = capability.canProvideFullTrack && !track.isUnavailable
        // 只有“能解析播放但不提供完整曲目”的来源才标记为试听；未注册能力的来源是未知而非试听。
        val previewOnly = capability.canResolvePlayback && !capability.canProvideFullTrack && !track.isUnavailable
        val resolvedCapability = if (track.isUnavailable) {
            capability.copy(healthStatus = SourceHealthStatus.UNAVAILABLE)
        } else {
            capability
        }
        return CatalogTrackCandidate(
            title = track.title,
            artists = splitArtistNames(track.artists),
            album = track.album.takeIf { it.isNotBlank() },
            durationMs = track.durationMs,
            version = RecordingVersion(SongVersionMatcher.kindsOf(track.title, track.album)),
            coverUrl = track.coverUrl,
            source = SourceTrackRef(
                providerId = providerId,
                trackId = track.id,
                providerName = track.providerName ?: providerId,
                isFullTrack = fullTrack,
                isPreview = previewOnly,
                durationMs = track.durationMs,
            ),
            capability = resolvedCapability,
            quality = quality.classified(),
            rights = catalogRightsFromLicense(track.license),
            trustTier = trustTier,
            officialExternalUrl = officialExternalUrl,
            providerOrder = providerOrder,
        )
    }

    fun localTrack(
        track: MusicTrack,
        quality: QualityEvidence = QualityEvidence(),
    ): CatalogTrackCandidate {
        val localCapability = SourceCapabilityDeclaration(
            providerId = LOCAL_PROVIDER_ID,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideLicenseInfo = false,
            healthStatus = SourceHealthStatus.HEALTHY,
        )
        return CatalogTrackCandidate(
            title = track.title,
            artists = splitArtistNames(track.artists),
            album = track.album.takeIf { it.isNotBlank() },
            durationMs = track.durationMs,
            version = RecordingVersion(SongVersionMatcher.kindsOf(track.title, track.album)),
            coverUrl = track.coverUrl,
            source = SourceTrackRef(
                providerId = LOCAL_PROVIDER_ID,
                trackId = track.id,
                providerName = "本地音乐",
                isFullTrack = true,
                durationMs = track.durationMs,
            ),
            capability = localCapability,
            quality = quality.classified(),
            rights = CatalogRightsBinding(playPermission = RightsPermissionStatus.NOT_APPLICABLE),
            trustTier = SourceTrustTier.LOCAL_USER_SELECTED,
        )
    }

    private fun splitArtistNames(artists: String): List<ArtistRef> = artists
        .split('/', ',', '&', ';', '、', '·')
        .map { ArtistRef(name = it.trim()) }
        .filter { it.name.isNotBlank() }

    const val LOCAL_PROVIDER_ID: String = "local"
}

/** 统一搜索结果状态：包含用户可见卡片、底层合并结果、本地-在线匹配与失败来源。 */
data class UnifiedCatalogSearchState(
    val view: CatalogSearchViewState = CatalogSearchViewState(),
    val result: CatalogSearchResult? = null,
    val localOnlineMatches: List<LocalOnlineMatch> = emptyList(),
    val failedProviders: List<String> = emptyList(),
    /** K6.14：来源曲目原始对象，仅供 UI 把统一卡片还原成可播放的 MusicTrack。 */
    val sourceTracks: Map<String, MusicTrack> = emptyMap(),
) {
    // K6.15：结果列表按 canonicalTrackId 建索引，避免每个卡片重组时线性扫描全部结果。
    private val mergedByCanonicalId: Map<String, MergedCatalogTrack> by lazy {
        result?.tracks.orEmpty().associateBy { it.canonicalTrackId }
    }

    private val playableQueueEntries: List<Pair<String, MusicTrack>> by lazy {
        view.cards.mapNotNull { card -> playableTrackFor(card)?.let { card.canonicalTrackId to it } }
    }

    private val playableQueueIndex: Map<String, Int> by lazy {
        playableQueueEntries.withIndex().associate { (index, entry) -> entry.first to index }
    }

    /** 统一结果中全部可播放卡片对应的来源曲目，按展示顺序排列，用于建立真实播放队列。 */
    val playableTracks: List<MusicTrack>
        get() = playableQueueEntries.map { it.second }

    /** 卡片在 [playableTracks] 中的队列下标；不可播放时为 null。 */
    fun playableQueueIndexFor(card: CatalogTrackCard): Int? = playableQueueIndex[card.canonicalTrackId]

    private fun playableCandidateFor(canonicalTrackId: String): CatalogTrackCandidate? {
        val merged = mergedByCanonicalId[canonicalTrackId] ?: return null
        // 本地文件的 rights 是 NOT_APPLICABLE（不是 ALLOWED），但用户自己的文件本来就可播放；
        // 必须先选本地来源，避免同一首歌被自动切换到在线来源。
        return merged.sources.firstOrNull { source ->
            source.trustTier == SourceTrustTier.LOCAL_USER_SELECTED && source.isFullTrack
        } ?: merged.bestPlayableSource ?: merged.sources.firstOrNull { source ->
            source.capability.canResolvePlayback &&
                source.capability.canProvideFullTrack &&
                source.rights.isPlayAllowed &&
                source.isFullTrack
        }
    }

    /** 卡片对应的最佳可播放来源；没有授权完整曲目时返回 null。 */
    fun playableTrackFor(card: CatalogTrackCard): MusicTrack? {
        val candidate = playableCandidateFor(card.canonicalTrackId) ?: return null
        return sourceTracks[candidate.source.playbackKey()]
    }

    /** 用户选择某个录音版本时，解析该版本对应的真实来源曲目。 */
    fun trackForVersion(version: CatalogVersionOption): MusicTrack? {
        val candidate = playableCandidateFor(version.canonicalTrackId) ?: return null
        return sourceTracks[candidate.source.playbackKey()]
    }
}

private fun SourceTrackRef.playbackKey(): String = "$providerId:$trackId"

/**
 * 组合层统一搜索服务：复用现有 [ProviderSearchRepository] / [LocalMusicRepository]，
 * 把各来源结果经 [CatalogTrackAdapter] 归一化后交给 [CatalogSearchMerger] 合并，再映射为
 * 面向普通用户的 [CatalogSearchViewState]。
 *
 * - 不修改既有 SearchFeature 的泛型契约与全关语义；
 * - 未注册能力声明的来源保持保守不可播放；
 * - 单个来源失败不影响其他来源，失败来源单独记录；
 * - 本地播放不会被自动切换为在线播放。
 */
class UnifiedCatalogSearchService(
    private val providerRepository: ProviderSearchRepository,
    private val localRepository: LocalMusicRepository,
    private val capabilities: SourceCapabilityRegistry,
    private val providerIdsForSearch: () -> List<String>,
    private val enabledProviderIds: () -> Set<String>? = { null },
    /** 当前搜索范围；统一搜索必须与旧搜索范围保持一致，不能忽略本地/单来源选择。 */
    private val scopeProvider: () -> SearchScope = { SearchScope.All },
    private val selectedProviderId: () -> String? = { null },
    private val scope: CoroutineScope,
    private val timeoutMillis: Long = UNIFIED_SEARCH_TIMEOUT_MILLIS,
    private val qualityResolver: (MusicTrack) -> QualityEvidence = { QualityEvidence() },
) {
    private val mutableState = MutableStateFlow(UnifiedCatalogSearchState())
    val state: StateFlow<UnifiedCatalogSearchState> = mutableState.asStateFlow()

    private var searchJob: Job? = null
    private var generation = 0L

    fun search(keyword: String, showProviderDetails: Boolean = false) {
        val currentGeneration = ++generation
        searchJob?.cancel()
        val query = keyword.trim()
        if (query.isEmpty()) {
            mutableState.value = UnifiedCatalogSearchState(
                view = CatalogSearchViewState(
                    query = "",
                    message = "请输入关键词",
                    emptyStateMessage = "请输入关键词",
                    showProviderDetails = showProviderDetails,
                ),
            )
            return
        }
        mutableState.value = mutableState.value.copy(
            view = CatalogSearchViewState(
                query = query,
                isLoading = true,
                message = "正在搜索：$query",
                showProviderDetails = showProviderDetails,
            ),
        )
        searchJob = scope.launch {
            val next = runCatching { execute(query, showProviderDetails) }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    UnifiedCatalogSearchState(
                        view = CatalogSearchViewState(
                            query = query,
                            message = "搜索失败，请稍后重试",
                            emptyStateMessage = "搜索失败，请稍后重试",
                            showProviderDetails = showProviderDetails,
                        ),
                    )
                }
            if (currentGeneration == generation) {
                mutableState.value = next
            }
        }
    }

    fun clear() {
        generation += 1L
        searchJob?.cancel()
        searchJob = null
        mutableState.value = UnifiedCatalogSearchState()
    }

    /** 直接执行一次统一搜索，供测试或非 UI 调用方使用。 */
    suspend fun execute(keyword: String, showProviderDetails: Boolean = false): UnifiedCatalogSearchState {
        val query = keyword.trim()
        if (query.isEmpty()) {
            return UnifiedCatalogSearchState(
                view = CatalogSearchViewState(
                    query = "",
                    message = "请输入关键词",
                    emptyStateMessage = "请输入关键词",
                    showProviderDetails = showProviderDetails,
                ),
            )
        }
        val searchScope = scopeProvider()
        val enabled = enabledProviderIds()
        val providerIds = when (searchScope) {
            SearchScope.Local -> emptyList()
            SearchScope.Provider -> listOfNotNull(
                selectedProviderId()?.takeIf(String::isNotBlank) ?: providerIdsForSearch().firstOrNull(),
            )
            SearchScope.All -> providerIdsForSearch()
        }.filter { providerId -> enabled == null || providerId in enabled }.distinct()
        val searchLocal = searchScope != SearchScope.Provider
        var localFailed = false
        val localTracks = if (!searchLocal) {
            emptyList()
        } else {
            try {
                withTimeout(timeoutMillis) { localRepository.search(query) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                localFailed = true
                emptyList()
            }
        }
        // 并发结果先返回各自成功/失败，再在主协程汇总失败来源，避免多个 async 同时写普通列表。
        val providerResults = coroutineScope {
            providerIds.map { providerId ->
                async {
                    val tracks = try {
                        withTimeout(timeoutMillis) {
                            providerRepository.searchAll(query, providerId)
                        }.tracks
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: TimeoutCancellationException) {
                        null
                    } catch (_: Exception) {
                        null
                    }
                    providerId to tracks
                }
            }.awaitAll()
        }
        val failedProviders = buildList {
            if (localFailed) add(CatalogTrackAdapter.LOCAL_PROVIDER_ID)
            providerResults.forEach { (providerId, tracks) ->
                if (tracks == null) add(providerId)
            }
        }
        val providerTracks = providerResults.map { (providerId, tracks) ->
            providerId to (tracks ?: emptyList())
        }

        val candidates = buildList {
            localTracks.forEach { add(CatalogTrackAdapter.localTrack(it)) }
            providerTracks.forEachIndexed { index, (providerId, tracks) ->
                val capability = capabilities.resolve(providerId)
                tracks.forEach { track ->
                    add(
                        CatalogTrackAdapter.fromMusicTrack(
                            track = track,
                            capability = capability,
                            providerOrder = index,
                            quality = qualityResolver(track),
                        ),
                    )
                }
            }
        }
        val sourceTracks = buildMap {
            localTracks.forEach { track ->
                put("${CatalogTrackAdapter.LOCAL_PROVIDER_ID}:${track.id}", track)
            }
            providerTracks.forEach { (providerId, tracks) ->
                tracks.forEach { track -> put("$providerId:${track.id}", track) }
            }
        }
        val mergeEnabled = enabled?.let { it + CatalogTrackAdapter.LOCAL_PROVIDER_ID }
        val merged = CatalogSearchMerger.merge(
            query = query,
            candidates = candidates,
            enabledProviderIds = mergeEnabled,
        )
        val localAssets = localTracks.map { track ->
            LocalLibraryEnhancer.toAudioAsset(track, quality = qualityResolver(track))
        }
        val matches = LocalLibraryEnhancer.analyze(localAssets, merged.tracks).onlineMatches
        val view = CatalogPresentationMapper.toViewState(
            result = merged,
            showProviderDetails = showProviderDetails,
        ).let { base ->
            base.copy(
                message = when {
                    failedProviders.isEmpty() -> base.message
                    base.cards.isEmpty() -> "搜索失败，请稍后重试"
                    else -> "${base.message}（部分来源暂时不可用）"
                },
                emptyStateMessage = if (base.cards.isEmpty() && failedProviders.isNotEmpty()) {
                    "搜索失败，请稍后重试"
                } else {
                    base.emptyStateMessage
                },
            )
        }
        return UnifiedCatalogSearchState(
            view = view,
            result = merged,
            localOnlineMatches = matches,
            failedProviders = failedProviders.distinct(),
            sourceTracks = sourceTracks,
        )
    }
}
