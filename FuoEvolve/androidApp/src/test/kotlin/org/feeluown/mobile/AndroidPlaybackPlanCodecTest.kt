package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.24-G Android 播放计划编解码测试：K6.24-E 新增线路隔离字段往返一致，
 * 缺字段的旧 JSON 解码为默认空集/0 且不抛异常。
 */
class AndroidPlaybackPlanCodecTest {
    private fun track() = MusicTrack(
        id = "stellarwave-aggregate:netease:347230",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "stellarwave-aggregate",
        sourceType = TrackSourceType.Provider,
        providerId = "stellarwave-aggregate:netease:347230",
    )

    @Test
    fun lineRecoveryFieldsRoundTrip() {
        val plan = PlaybackPlan(
            generation = 42L,
            requests = listOf(
                PlaybackRequest(
                    track = track(),
                    startPositionMs = 65_000L,
                    excludedBackendKeys = setOf("bileizhen-wy", "xinghai-wy"),
                    excludedCandidateTrackIds = setOf("qqmusic:0039MnYb0qxYhV"),
                ),
            ),
        )
        val decoded = plan.toJson().toPlaybackPlan()
        assertEquals(42L, decoded.generation)
        assertEquals(65_000L, decoded.requests.single().startPositionMs)
        assertEquals(setOf("bileizhen-wy", "xinghai-wy"), decoded.requests.single().excludedBackendKeys)
        assertEquals(setOf("qqmusic:0039MnYb0qxYhV"), decoded.requests.single().excludedCandidateTrackIds)
    }

    @Test
    fun legacyPlanWithoutRecoveryFieldsDecodesToDefaults() {
        val legacyJson = """
            {"generation":7,"requests":[{"track":{"id":"t1","title":"晴天","artists":"周杰伦","album":"叶惠美","source":"netease","source_type":"Provider"},"resolve_track":{"id":"t1","title":"晴天","artists":"周杰伦","album":"叶惠美","source":"netease","source_type":"Provider"},"queue_entry_id":0,"requested_part_index":-1,"unavailable_policy":"SmartReplace","replacement_provider_ids":[],"replacement_min_score":0.55,"use_original_metadata":true,"use_original_lyrics":true,"resolve_only_selected_replacement":false}]}
        """.trimIndent()
        val decoded = legacyJson.toPlaybackPlan()
        val request = decoded.requests.single()
        assertEquals(0L, request.startPositionMs)
        assertTrue(request.excludedBackendKeys.isEmpty())
        assertTrue(request.excludedCandidateTrackIds.isEmpty())
    }
}
