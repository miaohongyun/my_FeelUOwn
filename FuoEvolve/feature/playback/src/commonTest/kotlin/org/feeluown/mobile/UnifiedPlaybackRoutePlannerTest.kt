package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K6.14 C：统一播放路由进入真实播放链前的候选规划回归。 */
class UnifiedPlaybackRoutePlannerTest {
    private fun track(
        provider: String,
        title: String,
        artists: String,
        durationMs: Long = 269_000L,
    ): MusicTrack = MusicTrack(
        id = "$provider:$title",
        title = title,
        artists = artists,
        album = "叶惠美",
        source = provider,
        sourceType = TrackSourceType.Provider,
        durationMs = durationMs,
        providerId = provider,
    )

    private fun capabilities(): SourceCapabilityRegistry = SourceCapabilityRegistry(
        listOf("provider-a", "provider-b", "provider-c").map { providerId ->
            SourceCapabilityDeclaration(
                providerId = providerId,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                healthStatus = SourceHealthStatus.HEALTHY,
            )
        },
    )

    private fun planner(
        enabledProviderIds: Set<String>? = null,
    ): UnifiedPlaybackRoutePlanner = UnifiedPlaybackRoutePlanner(
        capabilities = capabilities(),
        enabledProviderIds = { enabledProviderIds },
        providerOrder = { listOf("provider-a", "provider-b", "provider-c") },
    )

    @Test
    fun sameRecordingIsOrderedBeforeOtherCandidates() {
        val original = track("provider-a", "晴天", "周杰伦")
        val same = track("provider-b", "晴天", "周杰伦")
        val other = track("provider-c", "七里香", "周杰伦")

        val result = planner().plan(original, listOf(other, same))

        assertEquals(listOf(original.id, same.id), result.orderedTracks.map { it.id })
        assertTrue(result.exclusions.any { it.reason == PlaybackRouteFailureKind.VERSION_MISMATCH })
    }

    @Test
    fun liveVersionIsNeverPlannedAsSameRecording() {
        val original = track("provider-a", "晴天", "周杰伦")
        val live = track("provider-b", "晴天（Live）", "周杰伦")

        val result = planner().plan(original, listOf(live))

        assertEquals(listOf(original.id), result.orderedTracks.map { it.id })
        assertTrue(
            result.exclusions.any {
                it.trackId == live.id && it.reason == PlaybackRouteFailureKind.VERSION_MISMATCH
            },
        )
    }

    @Test
    fun unknownLicenseDoesNotBlockExistingProductionResolver() {
        val original = track("provider-a", "晴天", "周杰伦")
        val same = track("provider-b", "晴天", "周杰伦")
        // 两首歌都没有 TrackLicense；搜索展示层仍保守标记不可播放，但生产 resolver 保持原有行为。
        val result = planner().plan(original, listOf(same))

        assertTrue(result.orderedTracks.any { it.id == same.id })
        assertFalse(result.exclusions.any { it.reason == PlaybackRouteFailureKind.RIGHTS_REJECTED })
    }

    @Test
    fun disabledProvidersAreExcludedFromPlannedOrder() {
        val original = track("provider-a", "晴天", "周杰伦")
        val disabled = track("provider-b", "晴天", "周杰伦")

        val result = planner(enabledProviderIds = setOf("provider-a")).plan(original, listOf(disabled))

        assertEquals(listOf(original.id), result.orderedTracks.map { it.id })
        assertTrue(
            result.exclusions.any {
                it.providerId == "provider-b" && it.reason == PlaybackRouteFailureKind.SOURCE_DISABLED
            },
        )
    }
}
