package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.24-G 统一路由硬门禁测试：去 fail-open 后，被排除候选绝不放回。
 */
class UnifiedPlaybackRoutePlannerGateTest {

    private fun track(
        provider: String,
        id: String,
        title: String = "晴天",
        artists: String = "周杰伦",
        durationMs: Long = 269_000L,
        tags: List<String> = emptyList(),
    ): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = "叶惠美",
        source = provider,
        sourceType = TrackSourceType.Provider,
        durationMs = durationMs,
        providerId = provider,
        providerTags = tags,
    )

    private fun planner(
        capabilities: SourceCapabilityRegistry = SourceCapabilityRegistry(),
        enabled: Set<String>? = setOf("provider-a", "provider-b", "provider-c"),
    ) = UnifiedPlaybackRoutePlanner(
        capabilities = capabilities,
        enabledProviderIds = { enabled },
        providerOrder = { listOf("provider-a", "provider-b", "provider-c") },
    )

    @Test
    fun allDisabledCandidatesReturnEmptyOrderedTracksWithoutFailOpen() {
        val original = track("provider-a", "a:1")
        val same = track("provider-b", "b:1")
        // 两个来源都不在启用集中 → 全部 SOURCE_DISABLED → orderedTracks 必须为空而非 fail-open 返回原候选。
        val result = planner(enabled = setOf("other-source")).plan(original, listOf(same))
        assertTrue(result.orderedTracks.isEmpty(), "去 fail-open 后全部被排除时 orderedTracks 必须为空")
        assertTrue(result.exclusions.all { it.reason == PlaybackRouteFailureKind.SOURCE_DISABLED })
    }

    @Test
    fun previewTagAndShortClipAreExcludedAsNotFullTrack() {
        val original = track("provider-a", "a:1")
        val previewTag = track("provider-b", "b:tag", tags = listOf("preview"))
        val shortClip = track("provider-c", "c:short", durationMs = 20_000L)

        val result = planner().plan(original, listOf(previewTag, shortClip))
        assertEquals(listOf(original.id), result.orderedTracks.map { it.id })
        val excludedIds = result.exclusions.filter {
            it.reason == PlaybackRouteFailureKind.PREVIEW_NOT_FULL_TRACK
        }.map { it.trackId }.toSet()
        assertEquals(setOf(previewTag.id, shortClip.id), excludedIds)
    }

    @Test
    fun unregisteredFullTrackIsNotKilledAsPreview() {
        // 能力注册表为空（未显式注册），但曲目是完整时长且启用的来源，不应被 PREVIEW_NOT_FULL_TRACK 误杀。
        val original = track("provider-a", "a:1")
        val candidate = track("provider-b", "b:1", durationMs = 270_000L)
        val result = planner(capabilities = SourceCapabilityRegistry()).plan(original, listOf(candidate))
        assertEquals(listOf(original.id, candidate.id), result.orderedTracks.map { it.id })
        assertTrue(result.exclusions.none { it.reason == PlaybackRouteFailureKind.PREVIEW_NOT_FULL_TRACK })
    }

    @Test
    fun crossPlatformSameRecordingWithoutIsrcStillMatches() {
        val original = track("provider-a", "wy:347230")
        val qq = track("provider-b", "tx:0039MnYb0qxYhV")
        val result = planner().plan(original, listOf(qq))
        assertEquals(listOf(original.id, qq.id), result.orderedTracks.map { it.id })
    }
}
