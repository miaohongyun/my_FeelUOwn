package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.31 G-FIX 回归：
 *
 * - G-FIX-1（G14a 根因）：resolve 返回的候选 payload 必须与请求曲目做身份一致性对称复核
 *   （与 SmartReplace 候选同口径），上游把 A 条目解析成 B 录音（实锤：「晴天(加速挑战版)」
 *   解析出原唱「晴天」/「RyaVocal」，后端媒体 ID 相同）时按「该候选解析失败/不匹配」处理，
 *   由 failover 推进下一候选，绝不把错配元数据回写队列曲目；
 * - G-FIX-2（G14b 根因）：QUEUE 循环模式下当前曲位于主队列末位时，预载窗口环绕纳入队列
 *   首项，保证自然绕回目标（G14b v3a 夜曲→晴天）在曲目结束前已进入预载。
 */
class K631GFixIdentityAndLookaheadTest {

    // ------------------------------------------------------------------
    // G-FIX-1：身份一致性门禁（纯函数）
    // ------------------------------------------------------------------

    @Test
    fun originalHitWithConsistentIdentityIsAdopted() {
        val requested = track("tx", "晴天", "周杰伦", durationMs = 269_000L)
        val payload = requested.payload()
        assertEquals(payload, resolveCandidatePayloadWithIdentityGate(requested, payload))
    }

    @Test
    fun originalHitWithMismatchedRecordingIsRejectedLikeG14a() {
        // G14a 实锤场景：搜索行「晴天(加速挑战版)/周杰伦」解析出原唱「晴天/RyaVocal」。
        val requested = track("tx", "晴天(加速挑战版)", "周杰伦", durationMs = 200_000L)
        val mismatched = payloadOf("tx", title = "晴天", artists = "RyaVocal", durationMs = 269_000L)
        assertNull(
            resolveCandidatePayloadWithIdentityGate(requested, mismatched),
            "上游把加速版条目解析成原唱录音时必须按候选失败处理，不得回写错配元数据",
        )
    }

    @Test
    fun versionMarkerMismatchIsRejected() {
        val requested = track("tx", "晴天", "周杰伦")
        val live = payloadOf("tx", title = "晴天 (Live)", artists = "周杰伦")
        assertNull(resolveCandidatePayloadWithIdentityGate(requested, live))
    }

    @Test
    fun blankPayloadMetadataFallsBackToRequestedIdentity() {
        val requested = track("tx", "晴天", "周杰伦")
        val blank = payloadOf("tx", title = "", artists = "")
        assertEquals(blank, resolveCandidatePayloadWithIdentityGate(requested, blank))
    }

    @Test
    fun multipartPayloadSkipsIdentityGate() {
        val requested = track("tx", "晴天", "周杰伦")
        val multipart = payloadOf("tx", title = "组曲合集", artists = "群星")
            .copy(parts = listOf(PlaybackPart(id = "p1", title = "晴天")))
        assertEquals(multipart, resolveCandidatePayloadWithIdentityGate(requested, multipart))
    }

    @Test
    fun nullResolvedStaysNull() {
        val requested = track("tx", "晴天", "周杰伦")
        assertNull(resolveCandidatePayloadWithIdentityGate(requested, null))
    }

    @Test
    fun identityGateRejectsMismatchedOriginalAndFailoverAdvancesToNextCandidate() = runTest {
        // 验证门禁返回 null 后 failover 按「该候选解析失败/不匹配」推进下一候选的机制：
        // 首候选（ORIGINAL）解析出身份错配 payload → 门禁拦截；次候选身份一致 → 被采纳。
        val requested = track("netease", "晴天(加速挑战版)", "周杰伦", durationMs = 200_000L)
        val nextCandidate = track(
            provider = "changqing-independent", title = "晴天(加速挑战版)",
            artists = "周杰伦", durationMs = 200_000L,
        )
        val resolve: suspend (MusicTrack) -> PlaybackPayload? = { candidate ->
            if (candidate.id == requested.id) {
                // 上游错配：条目 ID 不变，但返回的录音/元数据是原唱。
                payloadOf(candidate.id, title = "晴天", artists = "RyaVocal", durationMs = 269_000L)
            } else {
                candidate.payload()
            }
        }
        val failover = CrossProviderPlaybackFailover(
            health = ProviderHealthTracker(),
            resolve = resolve,
            search = { _, _ -> listOf(nextCandidate) },
            maxCandidates = PLAYBACK_MAX_CANDIDATES,
        )

        val result = failover.resolveWithCandidates(
            original = requested,
            providerIds = listOf("netease", "changqing-independent"),
            minScore = 0.5,
            allowProviderSearch = true,
            resolveOverride = { candidateTrack, _ ->
                resolveCandidatePayloadWithIdentityGate(candidateTrack, resolve(candidateTrack))
            },
        )

        assertEquals(nextCandidate.id, result.candidate.track.id)
        assertEquals("晴天(加速挑战版)", result.payload.title)
    }

    // ------------------------------------------------------------------
    // G-FIX-2：QUEUE 队尾预载窗口环绕
    // ------------------------------------------------------------------

    @Test
    fun queueLoopAtLastMainQueueEntryWrapsToHeadEntry() {
        val first = track("netease:1", "晴天")
        val second = track("netease:2", "七里香")
        val third = track("netease:3", "夜曲")
        val controller = PlaybackQueueController().apply {
            mainQueue = listOf(first, second, third)
            mainQueueIndex = 2
            repeatMode = RepeatMode.QUEUE
        }

        val wrap = controller.wrapAroundEntry()

        assertNotNull(wrap, "QUEUE 循环且当前位于主队列末位时必须给出绕回首项")
        assertEquals(first, wrap.track)
        assertTrue(wrap.id != controller.currentQueueEntryId(), "绕回目标不得是当前曲自身")
    }

    @Test
    fun singleRepeatDoesNotWrap() {
        val first = track("netease:1", "晴天")
        val second = track("netease:2", "夜曲")
        val controller = PlaybackQueueController().apply {
            mainQueue = listOf(first, second)
            mainQueueIndex = 1
            repeatMode = RepeatMode.SINGLE
        }

        assertNull(controller.wrapAroundEntry(), "SINGLE 单曲循环不引入环绕预载")
    }

    @Test
    fun offModeDoesNotWrap() {
        val first = track("netease:1", "晴天")
        val second = track("netease:2", "夜曲")
        val controller = PlaybackQueueController().apply {
            mainQueue = listOf(first, second)
            mainQueueIndex = 1
            repeatMode = RepeatMode.OFF
        }

        assertNull(controller.wrapAroundEntry(), "非循环模式保持原窗口行为")
    }

    @Test
    fun singleEntryQueueDoesNotWrap() {
        val only = track("netease:1", "晴天")
        val controller = PlaybackQueueController().apply {
            mainQueue = listOf(only)
            mainQueueIndex = 0
            repeatMode = RepeatMode.QUEUE
        }

        assertNull(controller.wrapAroundEntry(), "空队列/单首队列防御：绕回目标即当前曲")
    }

    @Test
    fun shuffleQueueDoesNotWrap() {
        val first = track("netease:1", "晴天")
        val second = track("netease:2", "夜曲")
        val controller = PlaybackQueueController().apply {
            mainQueue = listOf(first, second)
            mainQueueIndex = 1
            repeatMode = RepeatMode.QUEUE
            shuffleEnabled = true
        }

        assertNull(controller.wrapAroundEntry(), "乱序推进有自己的顺序，不按主队列下标推断绕回目标")
    }

    @Test
    fun lookaheadWindowAppendsWrapEntryWhenForwardWindowNotFull() {
        val current = entry(0, "夜曲")
        val wrap = entry(1, "晴天")
        val window = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = emptyList(),
            wrapEntry = wrap,
        )

        assertEquals(listOf(wrap), window)
    }

    @Test
    fun lookaheadWindowKeepsForwardOnlyWithoutWrapEntry() {
        val current = entry(0, "晴天")
        val next = entry(1, "七里香")
        val window = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = listOf(next),
            wrapEntry = null,
        )

        assertEquals(listOf(next), window)
    }

    @Test
    fun lookaheadWindowDoesNotDuplicateWrapEntry() {
        val current = entry(0, "晴天")
        val next = entry(1, "七里香")
        val wrap = entry(2, "夜曲")
        val window = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = listOf(next, wrap),
            wrapEntry = wrap,
        )

        assertEquals(listOf(next, wrap), window)
    }

    @Test
    fun lookaheadWindowDoesNotWrapWhenForwardWindowFull() {
        val current = entry(0, "晴天")
        val forward = (1..8).map { entry(it.toLong(), "曲目$it") }
        val wrap = entry(100, "绕回曲")
        val window = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = forward,
            wrapEntry = wrap,
        )

        assertEquals(forward, window)
    }

    @Test
    fun lookaheadWindowDoesNotWrapToCurrentEntry() {
        val current = entry(0, "晴天")
        val window = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = emptyList(),
            wrapEntry = current,
        )

        assertTrue(window.isEmpty(), "绕回目标即当前曲（单首队列）时不追加")
    }

    @Test
    fun lookaheadWindowNonLoopModeKeepsOriginalBehaviour() {
        // SINGLE/OFF 模式由 PlaybackQueueController.wrapAroundEntry 返回 null（见上方控制器用例），
        // 这里验证纯函数在 wrapEntry=null 时完全保持原前向窗口行为。
        val current = entry(0, "晴天")
        val forward = (1..3).map { entry(it.toLong(), "曲目$it") }
        val window = buildLookaheadWindowEntries(
            currentEntryId = current.id,
            afterCurrent = forward,
            wrapEntry = null,
        )

        assertEquals(forward, window)
        assertFalse(window.any { it.id == 99L })
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private fun track(
        provider: String,
        title: String,
        artists: String = "周杰伦",
        durationMs: Long? = null,
        id: String = "$provider:$title",
        providerTags: List<String> = emptyList(),
    ): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = "Album",
        source = provider,
        sourceType = TrackSourceType.Provider,
        durationMs = durationMs,
        providerId = id,
        providerTags = providerTags,
    )

    private fun payloadOf(
        id: String,
        title: String,
        artists: String,
        durationMs: Long? = null,
    ): PlaybackPayload = PlaybackPayload(
        url = "https://media.test/$id",
        title = title,
        artists = artists,
        album = "Album",
        source = "tx",
        durationMs = durationMs,
    )

    private fun MusicTrack.payload(): PlaybackPayload = payloadOf(
        id = id,
        title = title,
        artists = artists,
        durationMs = durationMs,
    )

    private fun entry(id: Long, title: String): PlaybackQueueEntry =
        PlaybackQueueEntry(id = id, track = track("netease:$id", title))
}
