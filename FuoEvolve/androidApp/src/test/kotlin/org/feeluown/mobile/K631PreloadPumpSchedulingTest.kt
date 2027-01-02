package org.feeluown.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.31 G-FIX 修复轮 2：预载泵调度硬不变量回归（并发峰值 ≤ 2、token 隔离、takeInFlight 复用）。
 *
 * 全部使用 CompletableDeferred 手动放行，不用固定 delay 制造时序抖动。
 */
class K631PreloadPumpSchedulingTest {

    private fun request(entryId: Long) = PlaybackRequest(
        track = MusicTrack(
            id = "track-$entryId",
            title = "曲目$entryId",
            artists = "歌手",
            album = "专辑",
            source = "netease",
            sourceType = TrackSourceType.Provider,
        ),
        queueEntryId = entryId,
    )

    @Test
    fun `滚动追加即时补位且实际并发峰值不超过上限`() = runTest {
        val gates = mutableMapOf<Long, CompletableDeferred<String>>()
        val attempts = mutableListOf<Long>()
        var active = 0
        var peak = 0
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attempts += id
                active += 1
                peak = maxOf(peak, active)
                try {
                    gates.getOrPut(id) { CompletableDeferred() }.await()
                } finally {
                    active -= 1
                }
            },
            onReady = { _, _, _ -> },
        )
        controller.reset(token = 31L, requests = listOf(request(2), request(3)), autoStart = true)
        advanceUntilIdle()
        assertEquals(listOf(2L, 3L), attempts, "两个并发槽须同时启动")
        assertEquals(2, active, "两个解析均在途")

        // 窗口滚动追加环绕首项：2 个槽已满，不得放大并发上限。
        controller.updateWindowPreservingStats(31L, listOf(request(2), request(3), request(4)))
        advanceUntilIdle()
        assertEquals(listOf(2L, 3L), attempts, "并发槽已满时新项排队，不得冲破并发上限")
        assertTrue(peak <= PreloadWindowController.MAX_CONCURRENT_PRELOADS, "并发峰值不得超过 2")

        // 任一在途解析释放后，空闲槽须立即接手新追加的环绕项。
        gates.getValue(2L).complete("prepared-2")
        advanceUntilIdle()
        assertTrue(4L in attempts, "空闲槽释放后须立即启动环绕项，不得等另一个慢解析结束")
        assertEquals(listOf(2L, 3L, 4L), attempts.sorted())
        gates.getValue(3L).complete("prepared-3")
        gates.getValue(4L).complete("prepared-4")
        advanceUntilIdle()
        assertEquals(setOf(2L, 3L, 4L), controller.readyEntryIds)
        assertEquals(0, active)
        assertTrue(peak <= PreloadWindowController.MAX_CONCURRENT_PRELOADS, "全程并发峰值不得超过 2")
    }

    @Test
    fun `旧token在途解析完成后不污染新窗口`() = runTest {
        val oldGate = CompletableDeferred<String>()
        val ready = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                if (req.queueEntryId == 2L) oldGate.await() else "prepared-${req.queueEntryId}"
            },
            onReady = { _, req, _ -> ready += req.queueEntryId!! },
            onPreloadFailed = { _, req, _ -> failed += req.queueEntryId!! },
        )
        controller.reset(token = 41L, requests = listOf(request(2)), autoStart = true)
        advanceUntilIdle()
        controller.reset(token = 42L, requests = listOf(request(3)), autoStart = true)
        oldGate.complete("stale-2")
        advanceUntilIdle()
        assertEquals(setOf(3L), controller.readyEntryIds, "旧 token 的解析成果不得写入新窗口 readyIds")
        assertEquals(listOf(3L), ready, "旧 token 不得触发 onReady")
        assertTrue(failed.isEmpty(), "旧 token 取消不得误报 onPreloadFailed")
    }

    @Test
    fun `takeInFlight复用同一次解析且不重复计数`() = runTest {
        val gate = CompletableDeferred<String>()
        var callCount = 0
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = {
                callCount += 1
                gate.await()
            },
            onReady = { _, _, _ -> },
        )
        controller.reset(token = 51L, requests = listOf(request(2)), autoStart = true)
        advanceUntilIdle()
        val inFlight = controller.takeInFlight("2:0")
        assertTrue(inFlight != null, "在途预载须可被起播请求接管")
        gate.complete("prepared-2")
        assertEquals("prepared-2", inFlight.await())
        advanceUntilIdle()
        assertEquals(1, callCount, "接管复用同一次解析，不得重新请求")
        assertEquals(setOf(2L), controller.readyEntryIds, "接管后同一次解析完成仍登记就绪")
    }
}
