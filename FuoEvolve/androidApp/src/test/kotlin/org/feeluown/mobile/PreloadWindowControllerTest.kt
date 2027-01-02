package org.feeluown.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.26-A 包 A 纯 JVM 虚拟时间测试：真实驱动 `PreloadWindowController` 协程泵。
 * 证明连续预载失败不需要当前首 STATE_ENDED 重入、窗口耗尽不自旋、更新窗口去重且重试有上限。
 */
class PreloadWindowControllerTest {

    private fun request(entryId: Long, title: String = "曲目$entryId") = PlaybackRequest(
        track = MusicTrack(
            id = "track-$entryId",
            title = title,
            artists = "歌手",
            album = "专辑",
            source = "netease",
            sourceType = TrackSourceType.Provider,
        ),
        queueEntryId = entryId,
    )

    @Test
    fun `第 2、3、4 首连续预载失败仍继续预载并成功备好第 5 首`() = runTest {
        val attempts = mutableListOf<Long>()
        val readyOrder = mutableListOf<Long>()
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attempts += id
                if (id in 2L..4L) throw CrossProviderPlaybackFailure(attempts = emptyList()) else "prepared-$id"
            },
            onReady = { _, req, prepared ->
                readyOrder += req.queueEntryId!!
                assertEquals("prepared-${req.queueEntryId}", prepared)
            },
        )

        controller.reset(token = 1L, requests = listOf(request(2), request(3), request(4), request(5)))
        controller.start()
        advanceUntilIdle()

        assertEquals(listOf(2L, 3L, 4L, 5L), attempts, "回调/预载顺序必须为 2→3→4→5，无需当前首 Ended 重入")
        assertEquals(listOf(5L), readyOrder, "只有第 5 首成功备好")
        assertEquals(setOf(2L, 3L, 4L), controller.failedPreloads.keys, "failedPreloads 必须记录 3 个不同 queueEntryId")
        assertEquals(PlaybackErrorKind.NO_SOURCE, controller.failedPreloads[2L]?.kind)
        assertEquals(1, controller.failedPreloads[2L]?.attemptCount)
        assertTrue(5L in controller.readyEntryIds)
        assertEquals(null, controller.inFlightEntryId)
    }

    @Test
    fun `预载窗口第2首无源第3首无源第4首可播时当前首不被打断且下一首为第4首`() = runTest {
        val attempts = mutableListOf<Long>()
        val readyOrder = mutableListOf<Long>()
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attempts += id
                if (id in 2L..3L) throw CrossProviderPlaybackFailure(attempts = emptyList()) else "prepared-$id"
            },
            onReady = { _, req, prepared ->
                readyOrder += req.queueEntryId!!
                assertEquals("prepared-${req.queueEntryId}", prepared)
            },
        )
        controller.reset(token = 11L, requests = listOf(request(2), request(3), request(4)), autoStart = true)
        advanceUntilIdle()

        assertEquals(listOf(2L, 3L, 4L), attempts, "第 2、3 首失败不得占时间线槽位，仍继续预载第 4 首")
        assertEquals(listOf(4L), readyOrder, "下一首备好的必须是第 4 首，且不向当前首写 Error")
        assertEquals(setOf(2L, 3L), controller.failedPreloads.keys)
        assertTrue(4L in controller.readyEntryIds)
    }

    @Test
    fun `窗口耗尽返回空后不产生自旋循环`() = runTest {
        var callCount = 0
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = {
                callCount += 1
                throw IllegalStateException("无可用音源")
            },
            onReady = { _, _, _ -> },
        )
        controller.reset(token = 1L, requests = listOf(request(2), request(3), request(4)), autoStart = true)
        advanceUntilIdle()
        val callsAtDrain = callCount
        assertEquals(3, callsAtDrain)
        assertTrue(controller.windowRequests.isEmpty())

        advanceTimeBy(60_000L)
        advanceUntilIdle()

        assertEquals(callsAtDrain, callCount, "窗口耗尽后推进 60s 虚拟时间预载次数不得增长")
    }

    @Test
    fun `updateLookaheadPlan 去重追加且不重试已失败 queueEntryId 超过上限`() = runTest {
        val attemptsById = mutableMapOf<Long, Int>()
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attemptsById[id] = (attemptsById[id] ?: 0) + 1
                if (id == 2L) throw PlaybackResolveTimeoutException("timeout") else "ok-$id"
            },
            onReady = { _, _, _ -> },
            maxAttemptsPerEntry = 2,
        )
        controller.reset(token = 7L, requests = listOf(request(2), request(3)), autoStart = true)
        advanceUntilIdle()
        assertEquals(1, attemptsById[2L])
        assertEquals(1, attemptsById[3L])

        val windowPlan = PlaybackPlan(
            generation = 7L,
            requests = listOf(request(1), request(2), request(2), request(3), request(4)),
            repeatMode = RepeatMode.QUEUE,
        )
        repeat(5) {
            controller.updateLookaheadPlan(windowPlan)
            advanceUntilIdle()
        }

        assertEquals(2, attemptsById[2L], "已失败 queueEntryId 最多补试 1 次（总尝试 ≤2），不得无限重试")
        assertEquals(1, attemptsById[3L], "已成功备好的 queueEntryId 不重复预载")
        assertEquals(1, attemptsById[4L], "新 queueEntryId 只被预载一次")
        assertTrue(controller.windowRequests.none { it.queueEntryId == 2L }, "失败后已从待预载队列移除")

        // 单曲循环下 updateLookaheadPlan 完全不追加窗口。
        val beforeSingleCalls = attemptsById.toMap()
        controller.updateLookaheadPlan(windowPlan.copy(repeatMode = RepeatMode.SINGLE))
        advanceUntilIdle()
        assertEquals(beforeSingleCalls, attemptsById)
    }

    @Test
    fun `pump在途时滚动追加环绕首项须立即启用空闲worker`() = runTest {
        val slowResolve = CompletableDeferred<String>()
        val attempts = mutableListOf<Long>()
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attempts += id
                if (id == 2L) slowResolve.await() else "prepared-$id"
            },
            onReady = { _, _, _ -> },
        )
        controller.reset(token = 21L, requests = listOf(request(2)), autoStart = true)
        advanceUntilIdle()
        assertEquals(listOf(2L), attempts)

        // 模拟倒数第 2 首起播后滚动窗口追加环绕首项：原 2 号冷解析仍在途，
        // 空闲 worker 必须立刻启动 3 号，不能等整个 pumpJob 结束（G14b v3a 根因）。
        controller.updateWindowPreservingStats(21L, listOf(request(2), request(3)))
        advanceUntilIdle()
        assertEquals(
            listOf(2L, 3L),
            attempts,
            "滚动追加的环绕项须在原预载在途时立即启动空闲 worker，不得排队等待原解析结束",
        )
        slowResolve.complete("prepared-2")
        advanceUntilIdle()
        assertEquals(setOf(2L, 3L), controller.readyEntryIds)
    }
}
