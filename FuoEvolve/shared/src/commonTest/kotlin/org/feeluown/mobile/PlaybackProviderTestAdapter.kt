package org.feeluown.mobile

/**
 * Test-only bridge for provider integration fixtures that exercise playback replacement policy.
 * Production provider repositories intentionally do not own unavailable-track replacement.
 *
 * These legacy shared fixtures reconstruct the logical playback track directly from the returned
 * payload instead of going through PlaybackStartCoordinator.withResolvedPayload(). Mirror the
 * coordinator's smart-replacement source normalization here so the fixture exercises the same
 * lyrics-routing semantics as the real playback chain.
 */
internal suspend fun KotlinProviderRepository.resolve(
    track: MusicTrack,
    unavailablePolicy: UnavailablePlaybackPolicy,
    smartReplacementProviderIds: Set<String>,
    smartReplacementMinScore: Double,
    smartReplacementUseOriginalMetadata: Boolean,
    smartReplacementUseOriginalLyrics: Boolean,
): PlaybackPayload {
    val payload = createPlaybackProviderPort(
        registry = this,
        search = this,
        catalog = this,
        source = this,
        failureMessage = { throwable, fallback, _ -> throwable.message ?: fallback },
        // runTest 虚拟时钟 + MockEngine：禁用单候选真实超时，避免调度器空闲时虚拟时钟跳过网络挂起直接超时。
        perCandidateTimeoutMs = 0L,
        // K6.29-A2：整体软预算同样按虚拟时钟计时，内层补全轮询的 delay 会把 9s 预算瞬间耗尽，
        // 故沿用同一口径在虚拟时钟 fixture 中关闭；预算行为由 K629AutoAdvanceAndFailoverBudgetTest 独立覆盖。
        overallBudgetMs = 0L,
    ).resolve(
        track = track,
        unavailablePolicy = unavailablePolicy,
        smartReplacementProviderIds = smartReplacementProviderIds,
        smartReplacementMinScore = smartReplacementMinScore,
        smartReplacementUseOriginalMetadata = smartReplacementUseOriginalMetadata,
        smartReplacementUseOriginalLyrics = smartReplacementUseOriginalLyrics,
    )
    return if (payload.isSmartReplacement) {
        payload.copy(source = payload.originalSource?.takeIf { it.isNotBlank() } ?: payload.source)
    } else {
        payload
    }
}
