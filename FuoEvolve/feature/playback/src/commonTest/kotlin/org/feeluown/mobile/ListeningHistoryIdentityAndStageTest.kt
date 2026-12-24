@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.feeluown.mobile

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.22-D：播放历史阶段区分、跨来源身份归并、单条删除与 recorder 元数据验证。 */
class ListeningHistoryIdentityAndStageTest {
    private class MemorySink : ListeningHistorySink {
        val records = mutableListOf<ListeningHistoryRecord>()
        override suspend fun upsert(record: ListeningHistoryRecord) {
            records += record
        }
    }

    private fun event(
        sessionKey: String,
        sourceId: String = "provider-a",
        sourceResourceId: String = "song-1",
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
        playedMs: Long = 0L,
        qualified: Boolean = false,
        completionReason: ListeningCompletionReason? = null,
        startedAtMillis: Long = 1_000L,
        metadataJson: String? = null,
    ): ListeningHistoryEvent {
        val identity = LibraryTrackIdentityResolver.resolve(
            title = title,
            artists = artists,
            album = album,
            providerId = sourceId,
            trackId = sourceResourceId,
        )
        val meta = metadataJson ?: buildString {
            append("{\"album\":\"").append(album).append("\"")
            append(",\"recordingKey\":\"").append(identity.recordingKey).append("\"")
            append(",\"playbackResourceKey\":\"").append(identity.playbackResourceKey).append("\"")
            append(",\"isPreview\":false")
            append(",\"versionKinds\":[")
            append(identity.versionKinds.joinToString(",") { "\"${it.name}\"" })
            append("]}")
        }
        return ListeningHistoryEvent(
            sessionKey = sessionKey,
            primaryResource = ListeningResourceSnapshot(
                resourceKey = "Track:${sourceId.length}:$sourceId:$sourceResourceId",
                type = ListeningResourceType.Track,
                sourceId = sourceId,
                sourceResourceId = sourceResourceId,
                title = title,
                subtitle = artists,
                metadataJson = meta,
            ),
            startedAtMillis = startedAtMillis,
            playedMs = playedMs,
            qualified = qualified,
            startReason = ListeningStartReason.UserSelection,
            completionReason = completionReason,
        )
    }

    private fun track(
        id: String = "track-1",
        title: String = "平凡之路",
        artists: String = "朴树",
        album: String = "猎户星座",
        provider: String = "netease",
    ) = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = provider,
        sourceType = TrackSourceType.Provider,
        providerId = provider,
        durationMs = 302_000L,
    )

    @Test
    fun stageClassifierNeverTreatsClickAsSuccessfulListening() {
        assertEquals(ListeningPlaybackStage.CLICKED, ListeningHistoryIdentityAndStage.stageOf(event("s1")))
        assertEquals(
            ListeningPlaybackStage.FAILED,
            ListeningHistoryIdentityAndStage.stageOf(event("s2", completionReason = ListeningCompletionReason.Error)),
        )
        assertEquals(
            ListeningPlaybackStage.USER_STOPPED,
            ListeningHistoryIdentityAndStage.stageOf(event("s3", completionReason = ListeningCompletionReason.Stopped)),
        )
        assertEquals(
            ListeningPlaybackStage.DECODED,
            ListeningHistoryIdentityAndStage.stageOf(event("s4", playedMs = 5_000L)),
        )
        assertEquals(
            ListeningPlaybackStage.EFFECTIVE_PLAYBACK,
            ListeningHistoryIdentityAndStage.stageOf(event("s5", playedMs = 40_000L, qualified = true)),
        )
        assertEquals(
            ListeningPlaybackStage.COMPLETED,
            ListeningHistoryIdentityAndStage.stageOf(
                event("s6", playedMs = 302_000L, qualified = true, completionReason = ListeningCompletionReason.Ended),
            ),
        )
        val clickedSignals = ListeningHistoryIdentityAndStage.signalsOf(event("s1"))
        assertFalse(clickedSignals.streamRead)
        assertFalse(clickedSignals.decoded)
        assertFalse(clickedSignals.effectivePlayback)
    }

    @Test
    fun crossSourceHistoryMergesByRecordingButKeepsVersionDifferences() {
        val studioA = event("s1", sourceId = "provider-a", sourceResourceId = "a-1", playedMs = 120_000L, qualified = true)
        val studioB = event("s2", sourceId = "provider-b", sourceResourceId = "b-2", playedMs = 90_000L, qualified = true, startedAtMillis = 2_000L)
        assertEquals(ListeningHistoryIdentityAndStage.recordingKeyOf(studioA), ListeningHistoryIdentityAndStage.recordingKeyOf(studioB))
        val live = event("s3", sourceId = "provider-a", sourceResourceId = "a-3", title = "平凡之路 (Live)", playedMs = 60_000L, qualified = true)
        assertFalse(ListeningHistoryIdentityAndStage.recordingKeyOf(studioA) == ListeningHistoryIdentityAndStage.recordingKeyOf(live))

        val merged = ListeningHistoryIdentityAndStage.mergeByRecording(listOf(studioA, studioB, live))
        assertEquals(2, merged.size)
        val studioGroup = merged.first { it.recordingKey == ListeningHistoryIdentityAndStage.recordingKeyOf(studioA) }
        assertEquals(2, studioGroup.eventCount)
        assertEquals(2, studioGroup.qualifiedPlayCount)
        assertEquals(210_000L, studioGroup.totalPlayedMs)
        assertEquals(listOf("s1", "s2"), studioGroup.sessionKeys)
    }

    @Test
    fun recorderWritesUnifiedIdentityMetadataAndNeverPromotesClickToQualified() = runTest {
        val sink = MemorySink()
        var wallClock = 1_000_000L
        var monotonicClock = 0L
        val recorder = ListeningHistoryRecorder(sink, backgroundScope, { wallClock }, { monotonicClock })
        val queue = PlaybackQueueState(
            lastPlaybackStartReason = PlaybackStartReason.USER_SELECTION,
            playbackStartSequence = 1L,
        )
        val liveTrack = track(title = "平凡之路 (Live)")
        recorder.onPlaybackState(PlaybackState(PlayerStatus.Playing, liveTrack, durationMs = 300_000L), queue)
        monotonicClock += 3_000L
        wallClock += 3_000L
        recorder.onPlaybackState(PlaybackState(PlayerStatus.Ended, liveTrack, durationMs = 300_000L), queue)
        runCurrent()

        val record = sink.records.last()
        val primaryResource = record.resources
            .first { it.relation == ListeningResourceRelationType.Primary }.resource
        val meta = assertNotNull(primaryResource.metadataJson)
        assertTrue(meta.contains("\"recordingKey\":\"lib-rec-meta-"))
        assertTrue(meta.contains("\"LIVE\"") || meta.contains("\"live\"") || meta.contains("LIVE") || meta.contains("Live"))
        assertFalse(record.qualified, "3 秒播放不得记为有效听过")
        val historyEvent = ListeningHistoryEvent(
            sessionKey = record.sessionKey,
            primaryResource = primaryResource,
            startedAtMillis = record.startedAtMillis,
            playedMs = record.playedMs,
            qualified = record.qualified,
            startReason = record.startReason,
            completionReason = record.completionReason,
        )
        assertEquals(ListeningPlaybackStage.DECODED, ListeningHistoryIdentityAndStage.stageOf(historyEvent))
    }
}
