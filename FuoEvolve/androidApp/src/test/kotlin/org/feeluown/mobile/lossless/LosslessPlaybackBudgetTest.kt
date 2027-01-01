package org.feeluown.mobile.lossless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.31 FIX-K631-3：验证「原音源 + 无损增强」总阻塞预算始终严格小于播放服务 8s 硬超时，
 * 避免外层超时把已解析好的原音源一起取消丢弃。
 */
class LosslessPlaybackBudgetTest {

    private val serviceHardTimeoutMs = 8_000L

    @Test
    fun `内部软预算严格小于播放服务8秒硬超时`() {
        assertTrue(PLAYBACK_RESOLVE_SOFT_BUDGET_MS < serviceHardTimeoutMs)
        assertTrue(PLAYBACK_RESOLVE_SOFT_BUDGET_MS - MIN_LOSSLESS_EXTRA_WAIT_MS > 0L)
    }

    @Test
    fun `原音源已就绪时基础解析2秒无损最多只等剩余5秒而非默认10秒`() {
        val budget = losslessPlaybackWaitBudgetMs(
            elapsedBaseMs = 2_000L,
            hasOriginalPayload = true,
            configuredWaitMs = 10_000L,
        )
        assertEquals(5_000L, budget)
        assertTrue(2_000L + budget < serviceHardTimeoutMs, "总耗时必须小于 8s 硬超时")
    }

    @Test
    fun `原音源已就绪但基础解析较慢剩余不足1点2秒时零等待立即放原音源`() {
        assertEquals(
            1_200L,
            losslessPlaybackWaitBudgetMs(elapsedBaseMs = 5_800L, hasOriginalPayload = true, configuredWaitMs = 10_000L),
            "恰好等于 1.2s 下限的剩余预算仍可用满 1.2s",
        )
        listOf(5_801L, 6_500L, 7_200L, 8_000L).forEach { elapsed ->
            val budget = losslessPlaybackWaitBudgetMs(
                elapsedBaseMs = elapsed,
                hasOriginalPayload = true,
                configuredWaitMs = 10_000L,
            )
            assertEquals(0L, budget, "elapsed=$elapsed 剩余预算不足以做有效无损检索，必须零等待")
        }
    }

    @Test
    fun `原音源已就绪且用户设置无损等待较短时尊重用户更短设置`() {
        val budget = losslessPlaybackWaitBudgetMs(
            elapsedBaseMs = 500L,
            hasOriginalPayload = true,
            configuredWaitMs = 2_000L,
        )
        assertEquals(2_000L, budget)
    }

    @Test
    fun `原音源解析失败时无损作为唯一兜底可用满剩余软预算且总耗时仍小于8秒`() {
        val fastFailureBudget = losslessPlaybackWaitBudgetMs(
            elapsedBaseMs = 300L,
            hasOriginalPayload = false,
            configuredWaitMs = 10_000L,
        )
        assertEquals(6_700L, fastFailureBudget)
        assertTrue(300L + fastFailureBudget < serviceHardTimeoutMs)

        val slowFailureBudget = losslessPlaybackWaitBudgetMs(
            elapsedBaseMs = 6_900L,
            hasOriginalPayload = false,
            configuredWaitMs = 10_000L,
        )
        assertEquals(100L, slowFailureBudget, "无原音源时不应用 1.2s 下限提前掐掉仅剩的兜底机会")
    }

    @Test
    fun `异常输入与零配置安全收敛不为负`() {
        assertEquals(0L, losslessPlaybackWaitBudgetMs(-100L, hasOriginalPayload = true, configuredWaitMs = 0L))
        assertEquals(0L, losslessPlaybackWaitBudgetMs(10_000L, hasOriginalPayload = false, configuredWaitMs = 10_000L))
        assertEquals(0L, losslessPlaybackWaitBudgetMs(100L, hasOriginalPayload = false, configuredWaitMs = -5L))
    }
}
