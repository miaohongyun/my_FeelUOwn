package org.feeluown.mobile

import kotlinx.coroutines.flow.StateFlow

/**
 * Provider primitive used by playback. Implementations resolve one concrete provider track only;
 * replacement search/ranking/fallback policy belongs to :feature:playback.
 */
interface PlaybackProviderSourcePort {
    suspend fun resolveTrack(track: MusicTrack): PlaybackPayload?

    /** K6.24-E：带后端排除的解析默认回退到普通解析，保持既有 fake/实现零破坏兼容。 */
    suspend fun resolveTrackExcluding(track: MusicTrack, excludedBackendKeys: Set<String>): PlaybackPayload? =
        resolveTrack(track)

    /**
     * K6.29-A1：播放链路专用解析入口；无 payload 时抛出带结构化来源原因的
     * [PlaybackSourceResolveException]，避免聚合失败被塌缩成裸 null。
     * 默认委托 [resolveTrackExcluding] 保持测试 fake 与下载/投屏旧调用零破坏。
     */
    suspend fun resolveTrackForPlayback(track: MusicTrack, excludedBackendKeys: Set<String>): PlaybackPayload? =
        resolveTrackExcluding(track, excludedBackendKeys)

    suspend fun lyrics(track: MusicTrack): String? = null
    suspend fun lyricsSearchKeyword(track: MusicTrack): String? = null
}

/** Resolution policy required by the playback start pipeline. */
interface PlaybackResolutionPort {
    suspend fun resolve(
        track: MusicTrack,
        unavailablePolicy: UnavailablePlaybackPolicy = DEFAULT_UNAVAILABLE_PLAYBACK_POLICY,
        smartReplacementProviderIds: Set<String> = emptySet(),
        smartReplacementMinScore: Double = DEFAULT_SMART_REPLACEMENT_MIN_SCORE,
        smartReplacementUseOriginalMetadata: Boolean = true,
        smartReplacementUseOriginalLyrics: Boolean = true,
    ): PlaybackPayload

    /**
     * K6.24-E：同曲换线恢复专用解析入口；默认参数保证所有旧实现无需改动即可编译。
     * 默认实现回退到 [resolve]，主播放端口覆写以真正排除已失败的后端与候选。
     */
    suspend fun resolveExcluding(
        track: MusicTrack,
        unavailablePolicy: UnavailablePlaybackPolicy = DEFAULT_UNAVAILABLE_PLAYBACK_POLICY,
        smartReplacementProviderIds: Set<String> = emptySet(),
        smartReplacementMinScore: Double = DEFAULT_SMART_REPLACEMENT_MIN_SCORE,
        smartReplacementUseOriginalMetadata: Boolean = true,
        smartReplacementUseOriginalLyrics: Boolean = true,
        excludedBackendKeys: Set<String> = emptySet(),
        excludedCandidateTrackIds: Set<String> = emptySet(),
        startPositionMs: Long = 0L,
    ): PlaybackPayload = resolve(
        track = track,
        unavailablePolicy = unavailablePolicy,
        smartReplacementProviderIds = smartReplacementProviderIds,
        smartReplacementMinScore = smartReplacementMinScore,
        smartReplacementUseOriginalMetadata = smartReplacementUseOriginalMetadata,
        smartReplacementUseOriginalLyrics = smartReplacementUseOriginalLyrics,
    )

    suspend fun resolveSelectedReplacement(
        track: MusicTrack,
        smartReplacementUseOriginalMetadata: Boolean = true,
        smartReplacementUseOriginalLyrics: Boolean = true,
        smartReplacementProviderIds: Set<String> = emptySet(),
    ): PlaybackPayload
}

/** Candidate discovery required by manual and automatic smart replacement. */
interface PlaybackReplacementProviderPort {
    suspend fun replacementCandidates(
        track: MusicTrack,
        smartReplacementProviderIds: Set<String> = emptySet(),
        smartReplacementMinScore: Double = DEFAULT_SMART_REPLACEMENT_MIN_SCORE,
    ): List<ReplacementCandidate>
}

/** Provider-backed lyrics operations owned by the playback feature. */
interface PlaybackLyricsProviderPort {
    suspend fun lyrics(track: MusicTrack): String? = null
    suspend fun lyricsSearchKeyword(track: MusicTrack): String? = null
}

/** Composite policy surface used while playback collaborators migrate to their narrow sub-ports. */
interface PlaybackPolicyPort :
    PlaybackResolutionPort,
    PlaybackReplacementProviderPort,
    PlaybackLyricsProviderPort

/**
 * Playback-owned provider surface. Stable provider capabilities are composed with a concrete-track
 * resolver, while unavailable-track and smart-replacement policy stays inside this feature.
 */
interface PlaybackProviderPort :
    ProviderRegistryRepository,
    ProviderSearchRepository,
    ProviderCatalogRepository,
    PlaybackPolicyPort {
    fun failureMessage(throwable: Throwable, fallback: String, providerId: String? = null): String
}

/** Optional diagnostic surface for K6.4 cross-provider health; not required by playback consumers. */
interface PlaybackProviderHealthPort {
    val providerHealth: ProviderHealthTracker
}

/** Internal owner/controller dependency name while those collaborators are progressively renamed. */
internal typealias ProviderPlaybackRepository = PlaybackPolicyPort

data class PlaybackFeatureSettings(
    val enabledProviderIds: Set<String> = emptySet(),
    val unavailablePlaybackPolicy: UnavailablePlaybackPolicy = DEFAULT_UNAVAILABLE_PLAYBACK_POLICY,
    val smartReplacementProviderIds: Set<String> = emptySet(),
    val smartReplacementMinScore: Double = DEFAULT_SMART_REPLACEMENT_MIN_SCORE,
    val smartReplacementUseOriginalMetadata: Boolean = true,
    val smartReplacementUseOriginalLyrics: Boolean = true,
    val smartReplacementSelections: Map<String, SmartReplacementSelection> = emptyMap(),
    val lyricsAssociations: Map<String, String> = emptyMap(),
    val lyricsAlignmentOffsetsMs: Map<String, Long> = emptyMap(),
)

/** Playback-owned preference projection and persistence commands. */
interface PlaybackSettingsPort {
    val state: StateFlow<PlaybackFeatureSettings>

    suspend fun awaitSettings(): PlaybackFeatureSettings
    suspend fun storeSmartReplacementSelections(value: Map<String, SmartReplacementSelection>)
    suspend fun storeLyricsAssociations(value: Map<String, String>)
    suspend fun storeLyricsAlignmentOffsetsMs(value: Map<String, Long>)
}

/** Download capability required only to prefer an already-downloaded source during playback. */
fun interface PlaybackDownloadPort {
    fun downloadedUri(trackId: String): String?
}
