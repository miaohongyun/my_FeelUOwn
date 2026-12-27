package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.25-C 包 C 必写单测：Provider 健康惩罚粒度。
 *
 * 守护 P0-3：单曲无版权/候选为 null（ContentUnavailable）是内容属性，不得触发 Provider 冷却；
 * 只有真实网络/超时/5xx 源故障才进入 15s 起步的冷却。
 */
class K625ProviderHealthTest {

    @Test
    fun `连续五首歌候选为 null 时主聚合源依然可用`() {
        var now = 1_000L
        val tracker = ProviderHealthTracker(nowMillis = { now })
        repeat(5) {
            tracker.recordFailure("stellarwave-aggregate", ProviderFailureKind.ContentUnavailable)
        }
        val snapshot = tracker.snapshot("stellarwave-aggregate")
        assertTrue(snapshot.isUsable, "单曲无版权不得冷却整个 Provider")
        assertEquals(ProviderHealthStatus.HEALTHY, snapshot.status)
        assertEquals(0, snapshot.consecutiveFailures)
        assertEquals(5L, snapshot.failedResolves)
        assertTrue(tracker.usableProviderIds(listOf("stellarwave-aggregate", "netease")).contains("stellarwave-aggregate"))
        // 后续正常歌曲照常选它
        tracker.recordSuccess("stellarwave-aggregate")
        assertEquals(ProviderHealthStatus.HEALTHY, tracker.snapshot("stellarwave-aggregate").status)
    }

    @Test
    fun `版权不可用同样不触发冷却`() {
        val tracker = ProviderHealthTracker(nowMillis = { 1_000L })
        repeat(3) {
            tracker.recordFailure("stellarwave-aggregate", ProviderFailureKind.CopyrightUnavailable)
        }
        assertTrue(tracker.isUsable("stellarwave-aggregate"))
        assertEquals(0, tracker.snapshot("stellarwave-aggregate").consecutiveFailures)
    }

    @Test
    fun `首次网络故障进入 15s 短冷却连续三次网络故障进入长冷却`() {
        var now = 1_000L
        val tracker = ProviderHealthTracker(
            nowMillis = { now },
            cooldownAfterFailureMillis = 15_000L,
            unavailableAfterFailures = 3,
            unavailableCooldownMillis = 300_000L,
        )
        tracker.recordFailure("stellarwave-aggregate", ProviderFailureKind.Network)
        assertEquals(ProviderHealthStatus.COOLDOWN, tracker.snapshot("stellarwave-aggregate").status)
        assertFalse(tracker.isUsable("stellarwave-aggregate"))
        assertEquals(now + 15_000L, tracker.snapshot("stellarwave-aggregate").cooldownUntilMillis)

        now += 20_000L
        tracker.recordFailure("stellarwave-aggregate", ProviderFailureKind.Network)
        tracker.recordFailure("stellarwave-aggregate", ProviderFailureKind.Network)
        assertEquals(ProviderHealthStatus.UNAVAILABLE, tracker.snapshot("stellarwave-aggregate").status)
        assertFalse(tracker.isUsable("stellarwave-aggregate"))
    }

    @Test
    fun `引擎播放失败按网络故障计入健康`() {
        val tracker = ProviderHealthTracker(nowMillis = { 1_000L })
        tracker.recordPlaybackFailure("stellarwave-aggregate")
        assertEquals(ProviderFailureKind.Network, tracker.snapshot("stellarwave-aggregate").lastFailureKind)
        assertFalse(tracker.isUsable("stellarwave-aggregate"))
    }
}
