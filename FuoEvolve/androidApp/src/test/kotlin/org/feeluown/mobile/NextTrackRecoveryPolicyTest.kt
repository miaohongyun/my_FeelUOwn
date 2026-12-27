package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.25-C 包 C 必写单测：预加载失败隔离与无源下一首有限连跳。
 *
 * 复现并守护旧 P0-3：下一首解析抛中文 CrossProviderPlaybackFailure 时，绝不向当前首发布 Error；
 * 播到队尾自动切下一首时有限连跳，单曲循环不连跳，达到上限清晰停止。
 */
class NextTrackRecoveryPolicyTest {

    private fun chineseNoSourceFailure() = CrossProviderPlaybackFailure(attempts = emptyList())

    @Test
    fun `下一首中文异常预加载不设置影响当前首的 Error`() {
        val policy = NextTrackRecoveryPolicy()
        val outcome = policy.preloadFailureOutcome(chineseNoSourceFailure())
        assertFalse(outcome.shouldPublishCurrentTrackError, "下一首失败绝不能污染当前首")
        assertEquals(PlaybackErrorKind.NO_SOURCE, outcome.kind)
        assertEquals("这首歌暂时没有可播放的来源", policy.userFacingResolveError(chineseNoSourceFailure()))
        assertFalse(policy.userFacingResolveError(chineseNoSourceFailure()).contains("http", ignoreCase = true))
    }

    @Test
    fun `连续三首无源第四首可播时有限跳过前三首且用户手动播放重置计数`() {
        val policy = NextTrackRecoveryPolicy(maxConsecutiveSkips = 5)
        for (skip in 1..3) {
            val decision = policy.decideAtEndOfTrack(
                isRepeatSingle = false,
                hasMoreTracks = true,
                failureKind = PlaybackErrorKind.NO_SOURCE,
            )
            assertTrue(decision is NextTrackEndDecision.SkipToNext)
            assertEquals(skip, decision.consecutiveSkips)
        }
        // 用户手动点播重置计数
        policy.resetOnManualPlay()
        val afterManual = policy.decideAtEndOfTrack(false, true, PlaybackErrorKind.NO_SOURCE)
        assertTrue(afterManual is NextTrackEndDecision.SkipToNext)
        assertEquals(1, afterManual.consecutiveSkips)
    }

    @Test
    fun `连续六首全无源在第五次连跳后停止不死循环`() {
        val policy = NextTrackRecoveryPolicy(maxConsecutiveSkips = 5)
        var decisions = 0
        var last: NextTrackEndDecision? = null
        while (decisions < 20) {
            val decision = policy.decideAtEndOfTrack(false, true, PlaybackErrorKind.NO_SOURCE)
            last = decision
            decisions++
            if (decision is NextTrackEndDecision.StopWithError) break
        }
        assertTrue(last is NextTrackEndDecision.StopWithError, "达到连跳上限必须停止，实际 $last")
        assertEquals(6, decisions, "5 次 SkipToNext + 1 次 StopWithError")
    }

    @Test
    fun `单曲循环下无源不连跳`() {
        val policy = NextTrackRecoveryPolicy()
        val decision = policy.decideAtEndOfTrack(true, true, PlaybackErrorKind.NO_SOURCE)
        assertTrue(decision is NextTrackEndDecision.HoldNoSource)
    }

    @Test
    fun `结构化错误分类覆盖中文异常超时与解析失败`() {
        val policy = NextTrackRecoveryPolicy()
        assertEquals(PlaybackErrorKind.NO_SOURCE, policy.classifyResolveFailure(chineseNoSourceFailure()))
        assertEquals(PlaybackErrorKind.TIMEOUT, policy.classifyResolveFailure(IllegalStateException("总预算超时")))
        assertEquals(PlaybackErrorKind.PARSING, policy.classifyResolveFailure(IllegalStateException("解析异常")))
    }
}
