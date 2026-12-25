package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope

typealias SearchFeatureController = SearchFeatureOwner<MusicTrack, ProviderSearchResults>
typealias SearchUiState = SearchFeatureState<MusicTrack, ProviderSearchResults>

/** Preserves the existing application-facing state constructor while ownership lives in :feature:search. */
@Suppress("FunctionName")
fun SearchUiState(
    query: String = "",
    searchScope: SearchScope = SearchScope.All,
    selectedSearchProviderId: String? = null,
    searchResults: List<MusicTrack> = emptyList(),
    providerSearchResults: ProviderSearchResults = ProviderSearchResults(),
    providerSearchTab: ProviderSearchTab = ProviderSearchTab.Comprehensive,
    isLoading: Boolean = false,
    message: String? = null,
): SearchUiState = SearchFeatureState(
    providerSearchResults = providerSearchResults,
    query = query,
    searchScope = searchScope,
    selectedSearchProviderId = selectedSearchProviderId,
    searchResults = searchResults,
    providerSearchTab = providerSearchTab,
    isLoading = isLoading,
    message = message,
)

/** Composition-root binding from application repositories to the physical Search feature module. */
fun createSearchFeatureController(
    providerRepository: ProviderSearchRepository,
    localRepository: LocalMusicRepository,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    providerExists: (String) -> Boolean,
    openSearch: () -> Unit,
    onPreferencesChanged: (SearchScope, String?) -> Unit,
    initialState: SearchUiState = SearchUiState(),
): SearchFeatureController = createSearchFeatureOwner(
    providerRepository = SearchProviderRepository { keyword, providerId ->
        providerRepository.searchAll(keyword, providerId)
    },
    localRepository = SearchLocalRepository(localRepository::search),
    resultOperations = AppSearchResultOperations,
    scope = scope,
    providerIdsForSearch = providerIdsForSearch,
    providerExists = providerExists,
    openSearch = openSearch,
    onPreferencesChanged = onPreferencesChanged,
    failureMessage = { throwable, providerId ->
        throwable.providerFailureOrNull(providerId)?.userMessage
            ?: throwable.toUserFacingMessage("搜索失败，请稍后重试")
    },
    initialState = initialState,
)

/** Keeps Recognition -> Search integration primitive at the physical feature boundary. */
fun SearchFeatureController.searchRecognizedSong(song: RecognizedSong) {
    searchRecognitionResult(song.title, song.artists)
}

/**
 * K6.14 生产来源能力注册表。
 *
 * 只把当前新安装默认启用的来源声明为可解析播放且提供完整曲目；其他来源仍按保守声明处理，
 * 用户显式开启后如果实际具备能力，可在后续专项按真实证据补充注册。这里不改变默认集合，
 * 也不把“搜索命中”或“HTTP 200”当作播放能力。
 */
fun createProductionSourceCapabilityRegistry(): SourceCapabilityRegistry = SourceCapabilityRegistry(
    // K6.24：按真实许可证/能力逐源声明。商业平台与主中文聚合源的版权许可未核实，
    // canProvideLicenseInfo = false；完整曲目判定在候选级结合试听标记与时长护栏兜底。
    DEFAULT_ENABLED_PROVIDER_IDS.map { providerId ->
        SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = providerId == PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID,
            canProvideLicenseInfo = false,
            healthStatus = SourceHealthStatus.HEALTHY,
        )
    } + listOf(
        // 已知 30 秒试听来源：可解析但不是完整曲目，统一路由不得把它们当完整播放候选。
        SourceCapabilityDeclaration(
            providerId = "nianxin-preview",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "apple-music-preview",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        // 移出默认启用集但保留生产注册的 CC/开放目录源：用户手动开启后可正常搜索与解析，
        // 逐作品许可在曲目级 TrackLicense 表达，这里按开放目录声明 canProvideLicenseInfo = true。
        *K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS.map { providerId ->
            SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                canProvideLicenseInfo = true,
                healthStatus = SourceHealthStatus.UNKNOWN,
            )
        }.toTypedArray(),
        // K6.19/K6.20：其余聚合壳默认不启用；能力注册允许手动开启时正常解析，
        // 高音质声明未获无损证据、许可未核实，故保守声明。
        SourceCapabilityDeclaration(
            providerId = "quandouya-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "publicweb-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        // K6.10 权利隔离的历史替代源：保留手动开启能力，不默认启用。
        SourceCapabilityDeclaration(
            providerId = "yiyin-chinesepop",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideLicenseInfo = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "xinghai-historical",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideLicenseInfo = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
    ),
)

/** K6.24 从新装默认集移出、但保留注册且允许用户手动开启的 CC/开放目录源。 */
val K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS = setOf(
    "modeb", "jamendo",
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
    "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
    "changqing-internetarchive", "tongyi-wikimedia",
    "yuningxi-incompetech", "fish-music-openmusicarchive",
    "suyin-audiomusic", "music-downloader-v6-legal",
)

/**
 * K6.13 组合根入口：创建统一曲库搜索服务。
 *
 * 复用现有 ProviderSearchRepository / LocalMusicRepository；能力声明由调用方显式注册，
 * 未注册来源保持保守不可播放。该服务不修改既有 SearchFeature 的全关语义与偏好设置。
 */
fun createUnifiedCatalogSearchService(
    providerRepository: ProviderSearchRepository,
    localRepository: LocalMusicRepository,
    capabilities: SourceCapabilityRegistry,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    enabledProviderIds: () -> Set<String>? = { null },
    scopeProvider: () -> SearchScope = { SearchScope.All },
    selectedProviderId: () -> String? = { null },
    timeoutMillis: Long = 12_000L,
    qualityResolver: (MusicTrack) -> QualityEvidence = { QualityEvidence() },
): UnifiedCatalogSearchService = UnifiedCatalogSearchService(
    providerRepository = providerRepository,
    localRepository = localRepository,
    capabilities = capabilities,
    providerIdsForSearch = providerIdsForSearch,
    enabledProviderIds = enabledProviderIds,
    scopeProvider = scopeProvider,
    selectedProviderId = selectedProviderId,
    scope = scope,
    timeoutMillis = timeoutMillis,
    qualityResolver = qualityResolver,
)

/**
 * K6.24 主搜索跨源同曲合并：同一录音室原曲在网易/QQ/聚合等多个来源命中时只展示一条。
 *
 * 合并键采用 [LibraryTrackIdentityResolver.ofTrack] 的 [LibraryTrackIdentity.recordingKey]
 * （规范化标题 + 全歌手集合 + 版本组合，ISRC 优先），保证 Live/演唱会、DJ/Remix、伴奏、
 * 翻唱、Explicit 等不同版本不误并；再用时长差做二次护栏（差超过 30s 且一方 < 60s 时不合并）。
 * 每组保留一条主展示 [MusicTrack]：优先中文聚合主源与原生中文源、录音室原唱、完整时长，
 * `bilibili` 等非录音室视频源排最后。空标题/空歌手回退到来源级键，不做模糊猜测。
 */
fun mergeLogicalSearchTracks(ordered: List<MusicTrack>): List<MusicTrack> {
    data class Group(val key: String, val representative: MusicTrack, val durationMs: Long?)
    val groups = LinkedHashMap<String, Group>()
    for (track in ordered) {
        val identity = LibraryTrackIdentityResolver.ofTrack(track)
        // 标题或歌手缺失时走来源级回退键，避免把不同来源的空元数据曲目误合并。
        val key = identity.recordingKey
        val existing = groups[key]
        if (existing == null) {
            groups[key] = Group(key, track, track.durationMs)
            continue
        }
        // 时长护栏：两者时长都已知且差异过大（一方 < 60s 且差值 > 30s）时不合并。
        val left = existing.durationMs
        val right = track.durationMs
        val durationConflict = left != null && right != null &&
            kotlin.math.abs(left - right) > 30_000L &&
            (left < 60_000L || right < 60_000L)
        if (durationConflict) {
            groups["$key|dur=${track.id}"] = Group("$key|dur=${track.id}", track, right)
            continue
        }
        if (searchTrackPriority(track) > searchTrackPriority(existing.representative)) {
            groups[key] = Group(key, track, right ?: left)
        }
    }
    return groups.values.map { it.representative }
}

/** 展示优先级：数值越大越优先，用于同曲合并时挑选主展示曲目。 */
private fun searchTrackPriority(track: MusicTrack): Int {
    val identity = LibraryTrackIdentityResolver.ofTrack(track)
    val versionBonus = when {
        identity.versionKinds.isNotEmpty() -> -40 // Live/伴奏/Remix/翻唱等版本降权
        else -> 0
    }
    val sourceBonus = when (track.source) {
        PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID -> 30
        "netease", "qqmusic" -> 20
        "bilibili" -> -30
        else -> 0
    }
    val durationBonus = when {
        (track.durationMs ?: 0L) < 45_000L -> -20 // 短试听降权
        else -> 0
    }
    return versionBonus + sourceBonus + durationBonus
}

internal object AppSearchResultOperations : SearchResultOperations<MusicTrack, ProviderSearchResults> {
    override fun empty(errorMessage: String?): ProviderSearchResults = ProviderSearchResults(errorMessage = errorMessage)

    override fun tracks(results: ProviderSearchResults): List<MusicTrack> =
        mergeLogicalSearchTracks(
            buildList {
                results.bestMatches.forEach { hit ->
                    if (hit is ProviderSearchHit.Track) add(hit.value)
                }
                addAll(results.tracks)
            }.distinctBy { it.id },
        )

    override fun merge(results: List<ProviderSearchResults>): ProviderSearchResults = ProviderSearchResults(
        tracks = mergeLogicalSearchTracks(roundRobin(results.map { it.tracks }).distinctBy { it.id }),
        playlists = roundRobin(results.map { it.playlists }).distinctBy { it.id },
        artists = roundRobin(results.map { it.artists }).distinctBy { it.id },
        albums = roundRobin(results.map { it.albums }).distinctBy { it.id },
        videos = roundRobin(results.map { it.videos }).distinctBy { it.id },
        bestMatches = results.flatMap { it.bestMatches }.distinctBy(::searchHitKey),
        errorMessage = results.mapNotNull { it.errorMessage }
            .distinct()
            .joinToString("；")
            .takeIf(String::isNotBlank),
    )

    override fun totalCount(results: ProviderSearchResults): Int =
        tracks(results).size +
            results.playlists.size +
            results.artists.size +
            results.albums.size +
            results.videos.size

    override fun errorMessage(results: ProviderSearchResults): String? = results.errorMessage

    override fun trackId(track: MusicTrack): String = track.id
}

private fun <T> roundRobin(groups: List<List<T>>): List<T> {
    if (groups.isEmpty()) return emptyList()
    val maxSize = groups.maxOfOrNull { it.size } ?: 0
    return buildList {
        repeat(maxSize) { index ->
            groups.forEach { group -> group.getOrNull(index)?.let(::add) }
        }
    }
}

private fun searchHitKey(hit: ProviderSearchHit): String = when (hit) {
    is ProviderSearchHit.Track -> "track:${hit.value.id}"
    is ProviderSearchHit.Artist -> "artist:${hit.value.id}"
    is ProviderSearchHit.Album -> "album:${hit.value.id}"
    is ProviderSearchHit.Playlist -> "playlist:${hit.value.id}"
    is ProviderSearchHit.Video -> "video:${hit.value.id}"
}
