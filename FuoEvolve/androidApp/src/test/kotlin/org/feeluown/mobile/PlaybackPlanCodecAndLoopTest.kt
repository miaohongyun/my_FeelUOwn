package org.feeluown.mobile

import androidx.media3.common.Player
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.26-A：resolveBudgetMs / 原元数据开关 JSON 往返、单曲循环原生映射与默认解析预算。 */
class PlaybackPlanCodecAndLoopTest {

    private fun track() = MusicTrack(
        id = "netease:1",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
        sourceType = TrackSourceType.Provider,
    )

    @Test
    fun resolveBudgetAndOriginalMetadataFlagsRoundTrip() {
        val plan = PlaybackPlan(
            generation = 99L,
            repeatMode = RepeatMode.SINGLE,
            requests = listOf(
                PlaybackRequest(
                    track = track(),
                    queueEntryId = 101L,
                    smartReplacementUseOriginalMetadata = false,
                    smartReplacementUseOriginalLyrics = false,
                    resolveBudgetMs = 3_500L,
                    excludedBackendKeys = setOf("vkeys-v3-tx"),
                ),
            ),
        )
        val decoded = plan.toJson().toPlaybackPlan()
        assertEquals(RepeatMode.SINGLE, decoded.repeatMode)
        val req = decoded.requests.single()
        assertEquals(3_500L, req.resolveBudgetMs)
        assertFalse(req.smartReplacementUseOriginalMetadata)
        assertFalse(req.smartReplacementUseOriginalLyrics)
        assertEquals(101L, req.queueEntryId)
    }

    @Test
    fun legacyJsonWithoutBudgetAndFlagsDecodesDefaults() {
        val legacy = """
            {"generation":3,"requests":[{"track":{"id":"t1"},"resolve_track":{"id":"t1"},"queue_entry_id":8}]}
        """.trimIndent()
        val plan = legacy.toPlaybackPlan()
        assertEquals(RepeatMode.QUEUE, plan.repeatMode)
        val req = plan.requests.single()
        assertNull(req.resolveBudgetMs)
        assertTrue(req.smartReplacementUseOriginalMetadata)
        assertTrue(req.smartReplacementUseOriginalLyrics)
    }

    @Test
    fun singleRepeatMapsToExoRepeatModeOneAndSkipsTimelineLookahead() {
        assertEquals(Player.REPEAT_MODE_ONE, targetExoRepeatMode(RepeatMode.SINGLE))
        assertEquals(Player.REPEAT_MODE_OFF, targetExoRepeatMode(RepeatMode.QUEUE))
        assertEquals(Player.REPEAT_MODE_OFF, targetExoRepeatMode(RepeatMode.OFF))
        assertFalse(shouldPreloadIntoTimeline(RepeatMode.SINGLE))
        assertTrue(shouldPreloadIntoTimeline(RepeatMode.QUEUE))
        assertTrue(shouldPreloadIntoTimeline(RepeatMode.OFF))
        assertEquals(8_000L, FuoPlaybackService.PLAYBACK_RESOLVE_TIMEOUT_MS)
    }
}
