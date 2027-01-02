package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlin.math.abs

/**
 * Composes provider-neutral catalog/search capabilities with a concrete-track resolver.
 * Smart replacement is deliberately implemented here rather than in provider aggregation.
 */
fun createPlaybackProviderPort(
    registry: ProviderRegistryRepository,
    search: ProviderSearchRepository,
    catalog: ProviderCatalogRepository,
    source: PlaybackProviderSourcePort,
    failureMessage: (Throwable, String, String?) -> String,
    health: ProviderHealthTracker = ProviderHealthTracker(),
    /** K6.14：统一路由使用的来源能力声明；未注册来源保持保守。 */
    sourceCapabilities: SourceCapabilityRegistry = SourceCapabilityRegistry(),
    enabledProviderIds: () -> Set<String>? = { null },
    providerOrder: () -> List<String> = { emptyList() },
    /** 单候选 resolve 超时（毫秒）；<=0 表示禁用（供 runTest 虚拟时钟 + MockEngine 确定性测试关闭）。 */
    perCandidateTimeoutMs: Long = 8_500L,
    /** K6.29-A2：单首解析整体软总预算（毫秒）；<=0 表示禁用（仅测试用）。 */
    overallBudgetMs: Long = 9_000L,
): PlaybackProviderPort = DefaultPlaybackProviderPort(
    registry = registry,
    search = search,
    catalog = catalog,
    source = source,
    failureMessage = failureMessage,
    providerHealth = health,
    sourceCapabilities = sourceCapabilities,
    enabledProviderIds = enabledProviderIds,
    providerOrder = providerOrder,
    perCandidateTimeoutMs = perCandidateTimeoutMs,
    overallBudgetMs = overallBudgetMs,
)

private class DefaultPlaybackProviderPort(
    private val registry: ProviderRegistryRepository,
    private val search: ProviderSearchRepository,
    private val catalog: ProviderCatalogRepository,
    private val source: PlaybackProviderSourcePort,
    private val failureMessage: (Throwable, String, String?) -> String,
    override val providerHealth: ProviderHealthTracker,
    private val sourceCapabilities: SourceCapabilityRegistry,
    private val enabledProviderIds: () -> Set<String>?,
    private val     providerOrder: () -> List<String>,
    perCandidateTimeoutMs: Long = 8_500L,
    overallBudgetMs: Long = 9_000L,
) : PlaybackProviderPort,
    PlaybackProviderHealthPort,
    PlaybackUnifiedRouteDiagnosticPort,
    ProviderRegistryRepository by registry,
    ProviderSearchRepository by search,
    ProviderCatalogRepository by catalog {

    private val failover = CrossProviderPlaybackFailover(
        health = providerHealth,
        resolve = { track -> source.resolveTrack(track) },
        search = { keyword, providerId -> search.search(keyword, providerId) },
        perCandidateTimeoutMs = perCandidateTimeoutMs,
        overallBudgetMs = overallBudgetMs,
    )

    private val routePlanner = UnifiedPlaybackRoutePlanner(
        capabilities = sourceCapabilities,
        enabledProviderIds = enabledProviderIds,
        providerOrder = providerOrder,
    )

    private val routeDiagnostics = MutablePlaybackUnifiedRouteDiagnostic()
    override val unifiedRouteSnapshot = routeDiagnostics.unifiedRouteSnapshot
    private var lineAttemptSequence: Long = 0L

    private fun recordRoute(
        original: MusicTrack,
        candidates: List<MusicTrack>,
        preferredTracks: List<MusicTrack>,
    ): UnifiedPlaybackRoutePlanner.Result {
        val planned = routePlanner.plan(original, candidates, preferredTracks)
        routeDiagnostics.update(
            PlaybackUnifiedRouteSnapshot(
                targetTrackId = original.id,
                plannedProviderIds = planned.orderedTracks.map { it.playbackProviderId() },
                exclusions = planned.exclusions,
                selectedProviderId = null,
            ),
        )
        return planned
    }


    /**
     * 计算本次允许搜索/解析的来源集合。
     *
     * 用户显式关闭的来源不得因为智能替换或跨来源搜索被重新启用；`enabledProviderIds`
     * 返回空集时同样保持空集，不回退默认集。
     */
    private suspend fun allowedProviderIds(requested: Set<String>): Set<String> {
        val base = if (requested.isEmpty()) {
            registry.providers().mapTo(linkedSetOf()) { it.providerId }
        } else {
            requested
        }
        val enabled = enabledProviderIds() ?: return base
        return base.intersect(enabled)
    }

    override suspend fun replacementCandidates(
        track: MusicTrack,
        smartReplacementProviderIds: Set<String>,
        smartReplacementMinScore: Double,
    ): List<ReplacementCandidate> {
        val original = track.asOriginalMediaTrack()
        val originalProviderId = original.providerSourceId()
        val providerIds = allowedProviderIds(smartReplacementProviderIds)
        // K6.24-D：候选发现并发执行，单源失败不影响其他来源。
        val candidates = supervisorScope {
            providerIds.map { providerId ->
                async {
                    if (providerId == originalProviderId) return@async emptyList()
                    try {
                        search.search("${original.title} ${original.artists}", providerId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        emptyList()
                    }
                }
            }.map { deferred -> deferred.await() }.flatten()
        }.filter { candidate -> isReplacementCompatible(original, candidate) }
        val ranked = sortReplacementScoreTies(
            origin = original,
            ranked = rankReplacementCandidates(
                candidates = candidates,
                minScore = smartReplacementMinScore,
                scoreOf = { candidate -> replacementScore(original, candidate) },
            ),
        )
        val planned = recordRoute(original, ranked.map { it.track }, emptyList())
        val plannedOrder = planned.orderedTracks.mapIndexed { index, track -> track.id to index }.toMap()
        return ranked.sortedBy { plannedOrder[it.track.id] ?: Int.MAX_VALUE }
    }

    override suspend fun resolve(
        track: MusicTrack,
        unavailablePolicy: UnavailablePlaybackPolicy,
        smartReplacementProviderIds: Set<String>,
        smartReplacementMinScore: Double,
        smartReplacementUseOriginalMetadata: Boolean,
        smartReplacementUseOriginalLyrics: Boolean,
    ): PlaybackPayload = resolveExcluding(
        track = track,
        unavailablePolicy = unavailablePolicy,
        smartReplacementProviderIds = smartReplacementProviderIds,
        smartReplacementMinScore = smartReplacementMinScore,
        smartReplacementUseOriginalMetadata = smartReplacementUseOriginalMetadata,
        smartReplacementUseOriginalLyrics = smartReplacementUseOriginalLyrics,
        excludedBackendKeys = emptySet(),
        excludedCandidateTrackIds = emptySet(),
        startPositionMs = 0L,
    )

    override suspend fun resolveExcluding(
        track: MusicTrack,
        unavailablePolicy: UnavailablePlaybackPolicy,
        smartReplacementProviderIds: Set<String>,
        smartReplacementMinScore: Double,
        smartReplacementUseOriginalMetadata: Boolean,
        smartReplacementUseOriginalLyrics: Boolean,
        excludedBackendKeys: Set<String>,
        excludedCandidateTrackIds: Set<String>,
        startPositionMs: Long,
    ): PlaybackPayload {
        val original = track.asOriginalMediaTrack()
        val replacementTrack = track.asReplacementMediaTrack()
        val providerIds = allowedProviderIds(smartReplacementProviderIds)
        val allowSearch = unavailablePolicy == UnavailablePlaybackPolicy.SmartReplace
        // K6.24-D：起播零串行——删除原曲解析前的跨源串行预搜索。
        // 原曲与用户已选替换先直接解析（点击即播）；只有原曲不可播且策略允许 SmartReplace 时，
        // 才由 failover 内部有界并发发现跨来源候选。
        // K6.24-E：同曲换线传入 excludedBackendKeys / excludedCandidateTrackIds，把排除下发到解析层。
        recordRoute(original, emptyList(), listOfNotNull(replacementTrack))
        val result = try {
            failover.resolveWithCandidates(
                original = original,
                preferredTracks = listOfNotNull(replacementTrack),
                providerIds = providerIds,
                minScore = smartReplacementMinScore,
                allowProviderSearch = allowSearch,
                preferPreferredTracks = replacementTrack != null,
                preRankedCandidates = emptyList(),
                excludedBackendKeys = excludedBackendKeys,
                excludedCandidateTrackIds = excludedCandidateTrackIds,
                resolveOverride = { candidateTrack, excluded ->
                    if (candidateTrack.id in excludedCandidateTrackIds) {
                        null
                    } else {
                        // K6.29-A1：播放链路专用入口，保证聚合失败原因不被塌缩成裸 null。
                        val resolved = source.resolveTrackForPlayback(candidateTrack, excluded)
                        // K6.31 G-FIX-1：候选音频身份一致性对称复核（与 SmartReplace 候选同口径）。
                        // 上游把 A 条目解析成 B 录音（G14a 实锤：搜索行「晴天(加速挑战版)」解析出原唱
                        // 「晴天」流且元数据为「晴天/RyaVocal」，后端媒体 ID 相同）时，视为该候选解析
                        // 失败返回 null，由 failover 推进下一候选；绝不把错配元数据回写队列曲目。
                        resolveCandidatePayloadWithIdentityGate(candidateTrack, resolved)
                    }
                },
            )
        } catch (failure: CrossProviderPlaybackFailure) {
            // 用户选择“跳过”时保持原有跳过语义；若已有结构化来源失败（限流/用户关源/源超时）则原样透传，
            // 不塌缩成 media not found 误报版权受限。
            if (unavailablePolicy == UnavailablePlaybackPolicy.Skip) {
                val structured = generateSequence(failure.cause) { it.cause }
                    .firstNotNullOfOrNull { it as? PlaybackSourceResolveException }
                if (structured != null) throw structured
                error("media not found: ${original.id}")
            }
            throw failure
        }
        val candidate = result.candidate
        routeDiagnostics.unifiedRouteSnapshot.value?.let { snapshot ->
            routeDiagnostics.update(snapshot.copy(selectedProviderId = candidate.providerId))
        }
        val basePayload = if (candidate.origin == PlaybackCandidateOrigin.ORIGINAL) {
            result.payload
        } else {
            val score = when (candidate.origin) {
                PlaybackCandidateOrigin.USER_SELECTED_REPLACEMENT -> track.replacementScore ?: 1.0
                else -> candidate.score
            }
            annotateSmartReplacement(
                payload = result.payload,
                original = original,
                candidate = candidate.track,
                score = score,
                useOriginalMetadata = smartReplacementUseOriginalMetadata,
                useOriginalLyrics = smartReplacementUseOriginalLyrics,
            ).copy(
                replacementStrategy = if (candidate.origin == PlaybackCandidateOrigin.USER_SELECTED_REPLACEMENT) {
                    track.replacementStrategy ?: "user_selected"
                } else {
                    candidate.origin.strategyLabel
                },
            )
        }
        val effectiveBackend = basePayload.backendId
        return basePayload.copy(
            lineAttemptKey = basePayload.lineAttemptKey
                ?: "${effectiveBackend ?: candidate.providerId}:${++lineAttemptSequence}",
            startPositionMs = startPositionMs.takeIf { it > 0L },
        )
    }

    override suspend fun resolveSelectedReplacement(
        track: MusicTrack,
        smartReplacementUseOriginalMetadata: Boolean,
        smartReplacementUseOriginalLyrics: Boolean,
        smartReplacementProviderIds: Set<String>,
    ): PlaybackPayload {
        val replacementTrack = track.asReplacementMediaTrack()
            ?: error("selected replacement is missing: ${track.id}")
        val allowedProviderIds = allowedProviderIds(smartReplacementProviderIds)
        if (replacementTrack.source !in allowedProviderIds) {
            error("selected replacement source is disabled: ${replacementTrack.source}")
        }
        val payload = try {
            source.resolveTrack(replacementTrack)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            providerHealth.recordFailure(replacementTrack.playbackProviderId())
            throw error
        } ?: run {
            providerHealth.recordFailure(replacementTrack.playbackProviderId())
            error("selected replacement is unavailable: ${replacementTrack.id}")
        }
        providerHealth.recordSuccess(replacementTrack.playbackProviderId())
        return annotateSmartReplacement(
            payload = payload,
            original = track.asOriginalMediaTrack(),
            candidate = replacementTrack,
            score = track.replacementScore ?: 1.0,
            useOriginalMetadata = smartReplacementUseOriginalMetadata,
            useOriginalLyrics = smartReplacementUseOriginalLyrics,
        ).copy(replacementStrategy = "user_selected")
    }

    override suspend fun lyrics(track: MusicTrack): String? =
        source.lyrics(track.asOriginalMediaTrack())

    override suspend fun lyricsSearchKeyword(track: MusicTrack): String? =
        source.lyricsSearchKeyword(track.asOriginalMediaTrack())

    override fun failureMessage(throwable: Throwable, fallback: String, providerId: String?): String =
        failureMessage.invoke(throwable, fallback, providerId)
}

internal fun annotateSmartReplacement(
    payload: PlaybackPayload,
    original: MusicTrack,
    candidate: MusicTrack,
    score: Double,
    useOriginalMetadata: Boolean,
    useOriginalLyrics: Boolean,
): PlaybackPayload = payload.copy(
    // A replacement substitutes exactly one logical queue track. Provider multipart metadata is
    // provider-internal continuation and must not become queue-local Next behavior.
    parts = emptyList(),
    currentPartIndex = -1,
    isSmartReplacement = true,
    originalId = original.id,
    originalTitle = original.title,
    originalArtists = original.artists,
    originalAlbum = original.album,
    originalSource = original.source,
    originalProviderName = original.providerName,
    originalCoverUrl = original.coverUrl,
    replacementId = candidate.id,
    replacementTitle = candidate.title,
    replacementArtists = candidate.artists,
    replacementAlbum = candidate.album,
    replacementSource = candidate.source,
    replacementProviderName = candidate.providerName,
    replacementCoverUrl = candidate.coverUrl,
    replacementStrategy = "title_artist_duration",
    replacementScore = score,
    title = if (useOriginalMetadata) original.title else candidate.title,
    artists = if (useOriginalMetadata) original.artists else candidate.artists,
    album = if (useOriginalMetadata) original.album else candidate.album,
    coverUrl = if (useOriginalMetadata) original.coverUrl else candidate.coverUrl,
    lyrics = if (useOriginalLyrics) original.lyrics else payload.lyrics,
)

private fun MusicTrack.asOriginalMediaTrack(): MusicTrack {
    if (!isSmartReplacement) return this
    val restoredId = originalId?.takeIf { it.isNotBlank() } ?: id
    val restoredSource = originalSource?.takeIf { it.isNotBlank() }
        ?: providerIdFromResource(restoredId)
        ?: source
    return copy(
        id = restoredId,
        providerId = restoredId,
        source = restoredSource,
        providerName = originalProviderName ?: providerName,
        title = originalTitle ?: title,
        artists = originalArtists ?: artists,
        album = originalAlbum ?: album,
        coverUrl = originalCoverUrl ?: coverUrl,
        isSmartReplacement = false,
        originalId = null,
        originalTitle = null,
        originalArtists = null,
        originalAlbum = null,
        originalSource = null,
        originalProviderName = null,
        originalCoverUrl = null,
        replacementId = null,
        replacementTitle = null,
        replacementArtists = null,
        replacementAlbum = null,
        replacementSource = null,
        replacementProviderName = null,
        replacementCoverUrl = null,
        replacementStrategy = null,
        replacementScore = null,
    )
}

private fun MusicTrack.asReplacementMediaTrack(): MusicTrack? {
    val restoredId = replacementId?.takeIf { it.isNotBlank() } ?: return null
    val restoredSource = replacementSource?.takeIf { it.isNotBlank() }
        ?: providerIdFromResource(restoredId)
        ?: return null
    return copy(
        id = restoredId,
        providerId = restoredId,
        source = restoredSource,
        providerName = replacementProviderName ?: providerName,
        title = replacementTitle ?: title,
        artists = replacementArtists ?: artists,
        album = replacementAlbum ?: album,
        coverUrl = replacementCoverUrl ?: coverUrl,
        isSmartReplacement = false,
        originalId = null,
        originalTitle = null,
        originalArtists = null,
        originalAlbum = null,
        originalSource = null,
        originalProviderName = null,
        originalCoverUrl = null,
        replacementId = null,
        replacementTitle = null,
        replacementArtists = null,
        replacementAlbum = null,
        replacementSource = null,
        replacementProviderName = null,
        replacementCoverUrl = null,
        replacementStrategy = null,
        replacementScore = null,
    )
}

private fun MusicTrack.providerSourceId(): String =
    source.takeIf { it.isNotBlank() }
        ?: providerId?.let(::providerIdFromResource)
        ?: providerIdFromResource(id)
        ?: ""

private fun providerIdFromResource(value: String): String? =
    value.substringBefore(':').takeIf { it.isNotBlank() && it != value }

internal fun replacementScore(origin: MusicTrack, candidate: MusicTrack): Double {
    if (candidate.source == BILIBILI_PROVIDER_ID) return bilibiliReplacementScore(origin, candidate)
    // K6.25-A/C：统一身份锚点判定歌手无交集的翻唱，强制不达标，绝不把原唱自动换成翻唱。
    val anchor = TrackIdentityAnchor.fromTrack(origin)
    val match = anchor.match(candidate.title, candidate.artists, candidate.album, candidate.durationMs)
    if (match.isCoverMismatch || SongVersionMatcher.isCoverAnnotation(candidate.title, candidate.artists)) {
        return 0.0
    }
    val titleScore = replacementTitleScore(origin, candidate)
    val artistScore = replacementArtistScore(origin, candidate)
    val originDurationMs = origin.durationMs
    val candidateDurationMs = candidate.durationMs
    val durationScore = if (originDurationMs == null || candidateDurationMs == null) {
        0.5
    } else {
        (1.0 - (abs(originDurationMs - candidateDurationMs).toDouble() / 30_000.0)).coerceIn(0.0, 1.0)
    }
    return titleScore * 0.55 + artistScore * 0.35 + durationScore * 0.10
}

private fun replacementTitleScore(origin: MusicTrack, candidate: MusicTrack): Double {
    val originTitle = normalizeReplacementText(SongVersionMatcher.stripTrailingVersionMarkers(origin.title))
    val candidateTitle = normalizeReplacementText(SongVersionMatcher.stripTrailingVersionMarkers(candidate.title))
    return when {
        originTitle == candidateTitle -> 1.0
        originTitle.contains(candidateTitle) || candidateTitle.contains(originTitle) -> 0.8
        else -> tokenSimilarity(originTitle, candidateTitle)
    }
}

private fun replacementArtistScore(origin: MusicTrack, candidate: MusicTrack): Double {
    val originArtists = normalizeReplacementText(origin.artists)
    val candidateArtists = normalizeReplacementText(candidate.artists)
    return when {
        originArtists == candidateArtists -> 1.0
        originArtists.contains(candidateArtists) || candidateArtists.contains(originArtists) -> 0.8
        else -> tokenSimilarity(originArtists, candidateArtists)
    }
}

/**
 * Recording-identity gate applied before a candidate is scored.
 *
 * Two failures are expensive enough to reject outright instead of merely scoring low:
 * - the candidate is a different recording version (live / cover / remix / instrumental ...),
 *   in either direction;
 * - the candidate is a different song that merely shares the title.
 *
 * Bilibili is exempt from the artist gate because its `artists` field is an uploader name,
 * not the performing artist; the uploader is already part of [bilibiliReplacementScore].
 */
internal fun isReplacementCompatible(origin: MusicTrack, candidate: MusicTrack): Boolean {
    val originVersions = originVersionKinds(origin)
    val candidateVersions = candidateVersionKinds(candidate)
    if (SongVersionMatcher.conflicts(originVersions, candidateVersions)) return false
    // K6.25-A/C：候选标题带「(原唱 XXX)」且标注歌手与条目歌手不符，一律判为他人翻唱。
    if (SongVersionMatcher.isCoverAnnotation(candidate.title, candidate.artists)) return false
    if (candidate.source == BILIBILI_PROVIDER_ID) return true
    // K6.25-A/C：复用统一身份锚点门禁（歌手无交集 / 硬版本冲突 / 时长差超阈值）。
    val anchor = TrackIdentityAnchor.fromTrack(origin)
    if (anchor.match(candidate.title, candidate.artists, candidate.album, candidate.durationMs).isCoverMismatch) {
        return false
    }
    val originDurationMs = origin.durationMs
    val candidateDurationMs = candidate.durationMs
    if (originDurationMs != null && candidateDurationMs != null && originDurationMs > 0 && candidateDurationMs > 0) {
        val delta = abs(originDurationMs - candidateDurationMs)
        if (delta > maxOf(3_000L, (originDurationMs * 0.02).toLong())) return false
    }
    // Missing artist metadata is unknown, not a mismatch; the weighted score still applies.
    if (origin.artists.isBlank() || candidate.artists.isBlank()) return true
    return replacementArtistScore(origin, candidate) >= MIN_REPLACEMENT_ARTIST_SCORE
}

internal fun originVersionKinds(track: MusicTrack): Set<SongVersionKind> =
    SongVersionMatcher.kindsOf(track.title, track.album)

/**
 * K6.31 G-FIX-1：resolve 阶段对候选 payload 做身份一致性门禁（纯函数，便于 JVM 单测）。
 *
 * - [resolved] 为 null 或分段 payload（parts 非空，顶层 title 不对应单曲身份）→ 原样放行；
 * - 其余情况走 [isPlaybackCandidateIdentityCompatible]：判冲突时返回 null，由 failover
 *   按「该候选解析失败/不匹配」语义推进下一候选。
 */
internal fun resolveCandidatePayloadWithIdentityGate(
    requested: MusicTrack,
    resolved: PlaybackPayload?,
): PlaybackPayload? =
    resolved?.takeIf { payload ->
        payload.parts.isNotEmpty() || isPlaybackCandidateIdentityCompatible(requested, payload)
    }

/**
 * K6.31 G-FIX-1：resolve 返回的 payload 与请求候选曲目之间的身份一致性对称复核。
 *
 * SmartReplace 候选在打分前已经过 [isReplacementCompatible] 门禁，但 ORIGINAL 直命中路径
 * （含用户显式点播）此前不做解析后身份复核，上游把 A 条目映射到 B 录音时（G14a 实锤：
 * 搜索行「晴天(加速挑战版)」解析出原唱「晴天」流，后端媒体 ID 相同），错配元数据会被
 * [FuoPlaybackService.resolvePlayback] 无条件回写队列曲目。
 *
 * 本函数把 payload 元数据视为候选曲目，与请求曲目走 [isReplacementCompatible] 同口径判定
 * （双向版本 kinds + 封面标注 + 身份锚点 + 歌手分）；payload 元数据缺失（blank）视为未知
 * 不误杀，时长缺失同样跳过时长门禁。判冲突时调用方应把该候选按「解析失败/不匹配」处理。
 */
internal fun isPlaybackCandidateIdentityCompatible(
    requested: MusicTrack,
    payload: PlaybackPayload,
): Boolean {
    val payloadAsCandidate = requested.copy(
        title = payload.title.ifBlank { requested.title },
        artists = payload.artists.ifBlank { requested.artists },
        album = payload.album.ifBlank { requested.album },
        durationMs = payload.durationMs ?: requested.durationMs,
    )
    return isReplacementCompatible(requested, payloadAsCandidate)
}

/**
 * Title and album are the primary version evidence; platform tags are only consulted when the
 * title carries no marker, because uploaders tag noisy metadata such as 「翻唱」 on live videos.
 */
internal fun candidateVersionKinds(track: MusicTrack): Set<SongVersionKind> {
    val fromTitle = SongVersionMatcher.kindsOf(track.title, track.album)
    if (fromTitle.isNotEmpty()) return fromTitle
    if (track.providerTags.isEmpty()) return emptySet()
    return SongVersionMatcher.kindsOf(track.providerTags.joinToString(" "))
}

private fun tokenSimilarity(left: String, right: String): Double {
    if (left.isBlank() || right.isBlank()) return 0.0
    val leftSet = left.toSet()
    val rightSet = right.toSet()
    val common = leftSet.intersect(rightSet).size.toDouble()
    return common / maxOf(leftSet.size, rightSet.size).toDouble()
}

internal fun rankReplacementCandidates(
    candidates: List<MusicTrack>,
    minScore: Double,
    scoreOf: (MusicTrack) -> Double,
): List<ReplacementCandidate> = candidates
    .map { candidate -> ReplacementCandidate(candidate, scoreOf(candidate)) }
    .filter { candidate -> candidate.score >= minScore }
    .sortedByDescending { candidate -> candidate.score }
    .distinctBy { candidate -> candidate.track.id }

internal suspend fun <T> selectRankedReplacementCandidate(
    candidates: List<ReplacementCandidate>,
    resolve: suspend (MusicTrack) -> T?,
): Triple<MusicTrack, Double, T>? {
    for (candidate in candidates) {
        val resolved = resolve(candidate.track) ?: continue
        return Triple(candidate.track, candidate.score, resolved)
    }
    return null
}

internal suspend fun <T> selectReplacementCandidate(
    candidates: List<MusicTrack>,
    minScore: Double,
    scoreOf: (MusicTrack) -> Double,
    resolve: suspend (MusicTrack) -> T?,
): Triple<MusicTrack, Double, T>? = selectRankedReplacementCandidate(
    candidates = rankReplacementCandidates(candidates, minScore, scoreOf),
    resolve = resolve,
)

internal fun bilibiliReplacementScore(origin: MusicTrack, candidate: MusicTrack): Double {
    val originTitle = normalizeReplacementTitle(origin.title)
    val candidateTitle = normalizeReplacementTitle(candidate.title)
    if (originTitle.isBlank() || candidateTitle.isBlank()) return 0.0

    var score = when {
        originTitle == candidateTitle -> BILIBILI_TITLE_EXACT_SCORE
        originTitle in candidateTitle || candidateTitle in originTitle -> BILIBILI_TITLE_CONTAINS_SCORE
        else -> BILIBILI_TITLE_EXACT_SCORE * replacementTextSimilarity(originTitle, candidateTitle)
    }

    val originArtists = replacementArtistMatchTexts(origin.artists)
    val candidateUploader = normalizeReplacementText(candidate.artists)
    val candidateRawTitle = normalizeReplacementText(candidate.title)
    val uploaderMatchesArtist = originArtists.any { artist -> replacementArtistMatches(artist, candidateUploader) }
    val titleMentionsArtist = originArtists.any { artist -> replacementArtistMatches(artist, candidateRawTitle) }
    score += when {
        uploaderMatchesArtist -> BILIBILI_UPLOADER_ARTIST_SCORE
        titleMentionsArtist -> BILIBILI_TITLE_ARTIST_SCORE
        else -> 0.0
    }

    val originVersions = replacementVersionKinds("${origin.title} ${origin.album}")
    val candidateTitleVersions = replacementVersionKinds(candidate.title)
    val candidateTagVersions = replacementVersionKinds(candidate.providerTags.joinToString(" "))
    val candidateVersions = candidateTitleVersions.ifEmpty { candidateTagVersions }
    score += BILIBILI_VERSION_SCORE * replacementVersionCompatibility(
        originVersions = originVersions,
        candidateVersions = candidateVersions,
        uploaderMatchesArtist = uploaderMatchesArtist,
    )
    if (hasReplacementVersionConflict(originVersions, candidateVersions, uploaderMatchesArtist)) {
        score -= BILIBILI_VERSION_CONFLICT_PENALTY
    }

    if (uploaderMatchesArtist) {
        score += when {
            BILIBILI_OFFICIAL_MEDIA_KEYWORDS.any { keyword -> keyword in candidateRawTitle } -> BILIBILI_OFFICIAL_MEDIA_SCORE
            "musicvideo" in candidateRawTitle || "mv" in candidateRawTitle -> BILIBILI_MV_SCORE
            else -> 0.0
        }
    }
    if (BILIBILI_QUALITY_KEYWORDS.any { keyword -> keyword in candidateRawTitle }) {
        score += BILIBILI_QUALITY_SCORE
    }

    score += replacementDurationScore(origin.durationMs, candidate.durationMs)
    return score.coerceIn(0.0, 1.0)
}

private fun normalizeReplacementTitle(value: String): String {
    var title = value
    REPLACEMENT_TITLE_DECORATION_PATTERNS.forEach { pattern -> title = pattern.replace(title, " ") }
    return normalizeReplacementText(title)
}

/** Bilibili scoring keeps its historical two-source evidence: title first, tags as fallback. */
private fun replacementVersionKinds(value: String): Set<SongVersionKind> =
    SongVersionMatcher.kindsOf(value)

private fun replacementVersionCompatibility(
    originVersions: Set<SongVersionKind>,
    candidateVersions: Set<SongVersionKind>,
    uploaderMatchesArtist: Boolean,
): Double = when {
    originVersions == candidateVersions -> 1.0
    originVersions.isEmpty() && candidateVersions.isNotEmpty() -> if (uploaderMatchesArtist) 0.5 else 0.0
    originVersions.isNotEmpty() && candidateVersions.isEmpty() -> 0.5
    originVersions.intersect(candidateVersions).isNotEmpty() -> 0.6
    else -> 0.0
}

private fun hasReplacementVersionConflict(
    originVersions: Set<SongVersionKind>,
    candidateVersions: Set<SongVersionKind>,
    uploaderMatchesArtist: Boolean,
): Boolean = when {
    originVersions.isNotEmpty() && candidateVersions.isNotEmpty() -> originVersions.intersect(candidateVersions).isEmpty()
    originVersions.isEmpty() && candidateVersions.isNotEmpty() -> !uploaderMatchesArtist
    originVersions.isNotEmpty() && candidateVersions.isEmpty() -> !uploaderMatchesArtist
    else -> false
}

private fun replacementDurationScore(originDurationMs: Long?, candidateDurationMs: Long?): Double {
    val originDuration = originDurationMs?.takeIf { it > 0 } ?: return BILIBILI_UNKNOWN_DURATION_SCORE
    val candidateDuration = candidateDurationMs?.takeIf { it > 0 } ?: return BILIBILI_UNKNOWN_DURATION_SCORE
    return when (abs(originDuration - candidateDuration)) {
        in 0L..3_000L -> 0.10
        in 3_001L..8_000L -> 0.095
        in 8_001L..15_000L -> 0.08
        in 15_001L..30_000L -> 0.04
        else -> 0.0
    }
}

private fun replacementTextSimilarity(left: String, right: String): Double {
    if (left.isBlank() || right.isBlank()) return 0.0
    val leftSet = left.toSet()
    val rightSet = right.toSet()
    return leftSet.intersect(rightSet).size.toDouble() / maxOf(leftSet.size, rightSet.size).toDouble()
}

private fun replacementArtistMatches(artist: String, value: String): Boolean {
    if (artist.length < 2 || value.length < 2) return false
    return artist in value || value in artist
}

private fun normalizeReplacementText(value: String): String =
    value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

private fun replacementArtistMatchTexts(value: String): List<String> {
    var parts = listOf(value)
    REPLACEMENT_ARTIST_SEPARATORS.forEach { separator -> parts = parts.flatMap { it.split(separator) } }
    return parts.map { normalizeReplacementText(it.trim()) }.filter { it.isNotBlank() }.distinct()
}

/**
 * Re-ranks candidates that already passed the configured replacement score threshold. Recording
 * identity is structural and therefore precedes the legacy score when versions conflict.
 */
internal fun sortReplacementScoreTies(
    origin: MusicTrack,
    ranked: List<ReplacementCandidate>,
): List<ReplacementCandidate> {
    if (ranked.size < 2) return ranked
    return ranked.withIndex()
        .sortedWith(
            compareByDescending<IndexedValue<ReplacementCandidate>> {
                replacementRecordingVersionRank(origin, it.value.track)
            }
                .thenByDescending { replacementCollaborationCoverage(origin, it.value.track) }
                .thenByDescending { it.value.score }
                .thenByDescending { replacementTieBreakConfidence(origin, it.value.track) }
                .thenBy { it.index },
        )
        .map { it.value }
}

internal fun replacementTieBreakConfidence(origin: MusicTrack, candidate: MusicTrack): Double {
    val titleScore = orderedTextSimilarity(origin.title, candidate.title)
    val artistScore = artistSetSimilarity(origin.artists, candidate.artists)
    val albumScore = exactMetadataMatch(origin.album, candidate.album)
    val durationScore = durationCloseness(origin.durationMs, candidate.durationMs)
    return titleScore * 0.45 + artistScore * 0.30 + albumScore * 0.15 + durationScore * 0.10
}

private fun replacementRecordingVersionRank(origin: MusicTrack, candidate: MusicTrack): Int =
    SongVersionMatcher.rank(
        requested = originVersionKinds(origin),
        candidate = SongVersionMatcher.kindsOf(
            candidate.title,
            candidate.album,
            candidate.providerTags.joinToString(" "),
        ),
    )

private fun replacementCollaborationCoverage(origin: MusicTrack, candidate: MusicTrack): Double {
    val originArtists = splitArtists(origin.artists)
    if (originArtists.size <= 1) return 1.0
    val evidence = normalizeTieBreakText("${candidate.title} ${candidate.artists}")
    if (evidence.isBlank()) return 0.0
    val matched = originArtists.count { artist -> artist.length >= 2 && artist in evidence }
    return matched.toDouble() / originArtists.size.toDouble()
}

private fun orderedTextSimilarity(leftValue: String, rightValue: String): Double {
    val left = normalizeTieBreakText(leftValue)
    val right = normalizeTieBreakText(rightValue)
    if (left.isBlank() || right.isBlank()) return 0.0
    if (left == right) return 1.0
    val longest = maxOf(left.length, right.length)
    val distance = levenshteinDistance(left, right)
    return (1.0 - distance.toDouble() / longest.toDouble()).coerceIn(0.0, 1.0)
}

private fun artistSetSimilarity(leftValue: String, rightValue: String): Double {
    val left = splitArtists(leftValue)
    val right = splitArtists(rightValue)
    if (left.isEmpty() || right.isEmpty()) return 0.0
    if (left == right) return 1.0
    val intersection = left.intersect(right).size.toDouble()
    val union = left.union(right).size.toDouble()
    return if (union == 0.0) 0.0 else intersection / union
}

private fun exactMetadataMatch(leftValue: String, rightValue: String): Double {
    val left = normalizeTieBreakText(leftValue)
    val right = normalizeTieBreakText(rightValue)
    if (left.isBlank() || right.isBlank()) return 0.0
    return if (left == right) 1.0 else 0.0
}

private fun durationCloseness(left: Long?, right: Long?): Double {
    val leftDuration = left?.takeIf { it > 0 } ?: return 0.0
    val rightDuration = right?.takeIf { it > 0 } ?: return 0.0
    return when (abs(leftDuration - rightDuration)) {
        in 0L..3_000L -> 1.0
        in 3_001L..10_000L -> 0.5
        else -> 0.0
    }
}

private fun splitArtists(value: String): Set<String> {
    val expanded = Regex("(?i)\\b(feat|featuring|ft|with)\\b\\.?").replace(value, "/")
    return Regex("\\s*(?:/|、|,|，|;|；|&|\\+|＋|×)\\s*")
        .split(expanded)
        .map(::normalizeTieBreakText)
        .filter { it.isNotBlank() }
        .toSet()
}

private fun levenshteinDistance(left: String, right: String): Int {
    if (left.isEmpty()) return right.length
    if (right.isEmpty()) return left.length
    var previous = IntArray(right.length + 1) { it }
    var current = IntArray(right.length + 1)
    left.forEachIndexed { leftIndex, leftChar ->
        current[0] = leftIndex + 1
        right.forEachIndexed { rightIndex, rightChar ->
            val insertion = current[rightIndex] + 1
            val deletion = previous[rightIndex + 1] + 1
            val substitution = previous[rightIndex] + if (leftChar == rightChar) 0 else 1
            current[rightIndex + 1] = minOf(insertion, deletion, substitution)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[right.length]
}

private fun normalizeTieBreakText(value: String): String =
    value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

private const val BILIBILI_PROVIDER_ID = "bilibili"

/**
 * Minimum artist similarity for an automatic cross-provider replacement.
 *
 * Title alone is not identity: 同名歌曲、翻唱与纯音乐上传都可能共用标题。Providers expose the
 * performing artist for every source except Bilibili (uploader), so this gate is skipped there.
 */
private const val MIN_REPLACEMENT_ARTIST_SCORE = 0.50
private const val BILIBILI_TITLE_EXACT_SCORE = 0.45
private const val BILIBILI_TITLE_CONTAINS_SCORE = 0.42
private const val BILIBILI_UPLOADER_ARTIST_SCORE = 0.25
private const val BILIBILI_TITLE_ARTIST_SCORE = 0.10
private const val BILIBILI_VERSION_SCORE = 0.10
private const val BILIBILI_VERSION_CONFLICT_PENALTY = 0.15
private const val BILIBILI_OFFICIAL_MEDIA_SCORE = 0.10
private const val BILIBILI_MV_SCORE = 0.05
private const val BILIBILI_QUALITY_SCORE = 0.02
private const val BILIBILI_UNKNOWN_DURATION_SCORE = 0.05
private val BILIBILI_OFFICIAL_MEDIA_KEYWORDS = listOf("officialmusicvideo", "officialvideo", "officialmv")
private val BILIBILI_QUALITY_KEYWORDS = listOf("hires")
private val REPLACEMENT_COVER_PATTERNS = listOf(
    Regex("\\bcover\\b", RegexOption.IGNORE_CASE), Regex("翻唱"), Regex("歌ってみた"), Regex("弾いてみた"),
)
private val REPLACEMENT_REMIX_PATTERNS = listOf(Regex("\\bremix\\b", RegexOption.IGNORE_CASE), Regex("重混"))
private val REPLACEMENT_LIVE_PATTERNS = listOf(
    Regex("\\blive\\b", RegexOption.IGNORE_CASE), Regex("现场"), Regex("現場"), Regex("ライブ"),
)
private val REPLACEMENT_INSTRUMENTAL_PATTERNS = listOf(
    Regex("\\binstrumental\\b", RegexOption.IGNORE_CASE),
    Regex("\\boff[ -]?vocal\\b", RegexOption.IGNORE_CASE),
    Regex("\\bkaraoke\\b", RegexOption.IGNORE_CASE),
    Regex("伴奏"), Regex("纯音乐"), Regex("純音樂"),
)
private val REPLACEMENT_MEDIA_DECORATION_PATTERNS = listOf(
    Regex("\\bofficial[ -]?(?:music[ -]?)?video\\b", RegexOption.IGNORE_CASE),
    Regex("\\bofficial[ -]?mv\\b", RegexOption.IGNORE_CASE),
    Regex("\\bmusic[ -]?video\\b", RegexOption.IGNORE_CASE),
    Regex("\\bmv\\b", RegexOption.IGNORE_CASE),
    Regex("\\bhi[ -]?res\\b", RegexOption.IGNORE_CASE),
)
private val REPLACEMENT_TITLE_DECORATION_PATTERNS =
    REPLACEMENT_COVER_PATTERNS + REPLACEMENT_REMIX_PATTERNS + REPLACEMENT_LIVE_PATTERNS +
        REPLACEMENT_INSTRUMENTAL_PATTERNS + REPLACEMENT_MEDIA_DECORATION_PATTERNS
private val REPLACEMENT_ARTIST_SEPARATORS = listOf(" / ", "/", "、", ",", "，", ";", "；", "&", "+", "＋")
