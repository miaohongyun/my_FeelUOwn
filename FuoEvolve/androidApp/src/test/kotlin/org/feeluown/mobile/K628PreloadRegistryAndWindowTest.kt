package org.feeluown.mobile

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.28-A2/A3/A5 包 A 纯 JVM 测试：
 * - 预载小并发（并发度 2，第 2 项 1s 就绪不被第 1 项 8s 阻塞，峰值 ≤ 2）；
 * - takeInFlight 接管后同一键只解析一次且仍能完成；
 * - 预载失败按 kind 分级（仅 NO_SOURCE 进预跳过集，TIMEOUT 不剥夺试播权）；
 * - TTL 120s、URL expires 过期与 401/403 每代最多刷新一次闸门。
 */
class K628PreloadRegistryAndWindowTest {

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
    fun `预载并发度2且第2项1s先就绪峰值不超过2`() = runTest {
        var active = 0
        var peak = 0
        val readyAt = mutableMapOf<Long, Long>()
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                active += 1
                peak = maxOf(peak, active)
                try {
                    if (req.queueEntryId == 1L) delay(8_000) else delay(1_000)
                    "prepared-${req.queueEntryId}"
                } finally {
                    active -= 1
                }
            },
            onReady = { _, req, _ -> readyAt[req.queueEntryId!!] = testScheduler.currentTime },
        )
        controller.reset(token = 1L, requests = listOf(request(1), request(2)), autoStart = true)
        advanceUntilIdle()
        assertEquals(1_000L, readyAt[2L], "第 2 项应在 1s 就绪，不被第 1 项 8s 阻塞")
        assertEquals(8_000L, readyAt[1L])
        assertEquals(2, peak, "同时在途预载峰值必须为 2")
        assertEquals(setOf(1L, 2L), controller.readyEntryIds)
    }

    @Test
    fun `takeInFlight接管后同键只解析一次且仍完成`() = runTest {
        var resolves = 0
        var readyCount = 0
        val controller = PreloadWindowController<String>(
            scope = this,
            resolveAndPrepare = { req ->
                resolves += 1
                delay(500)
                "prepared-${req.queueEntryId}"
            },
            onReady = { _, _, _ -> readyCount += 1 },
        )
        controller.reset(token = 1L, requests = listOf(request(7)), autoStart = true)
        runCurrent()
        val taken = controller.takeInFlight("7:0")
        assertNotNull(taken, "在途预载应可被起播接管")
        advanceUntilIdle()
        assertEquals("prepared-7", taken.await())
        assertEquals(1, resolves, "接管复用同一次解析，不得重复调用 resolve")
        assertEquals(1, readyCount, "被接管的 Deferred 完成后仍应通知 onReady 写注册表")
    }

    @Test
    fun `TIMEOUT失败进failedEntryIds但不进可跳过集且NO_SOURCE才可跳过`() {
        var now = 1_000L
        val registry = PlaybackPreloadRegistry<String>(clock = { now })
        val req2 = request(2)
        val req3 = request(3)
        registry.registerWindow(11L, listOf(req2, req3))

        registry.onPreloadFailed(11L, 11L, req2, PlaybackErrorKind.TIMEOUT)
        assertTrue(2L in registry.failedEntryIds())
        assertTrue(2L !in registry.skippablePreloadFailedEntryIds(), "TIMEOUT 不得进入预跳过集")

        registry.onPreloadFailed(11L, 11L, req3, PlaybackErrorKind.NO_SOURCE)
        assertTrue(3L in registry.skippablePreloadFailedEntryIds(), "NO_SOURCE 才允许预跳过")
        assertTrue(2L !in registry.skippablePreloadFailedEntryIds())

        registry.clearFailedForRetry(req3)
        assertTrue(3L !in registry.failedEntryIds())
        assertTrue(3L !in registry.skippablePreloadFailedEntryIds())
    }

    @Test
    fun `预载TTL119s命中121s过期且URL过期参数不可复用`() {
        var now = 1_790_000_000_000L
        val registry = PlaybackPreloadRegistry<String>(clock = { now })
        val req = request(5)
        registry.registerWindow(21L, listOf(req))
        assertTrue(registry.onReady(21L, 21L, req, "prepared"))
        val usable: (String, PlaybackRequest) -> Boolean = { _, _ -> true }

        now += 119_000L
        assertTrue(registry.peekUsable(req, usable))
        assertEquals("prepared", registry.consume(req, usable))
        assertTrue(5L !in registry.readyEntryIds(), "consume 后应从 ready 集移除")

        // 重新就绪后推进 121s：TTL 过期，consume/peekUsable 均未命中且从 ready 集清理。
        registry.onReady(21L, 21L, req, "prepared-2")
        now += 121_000L
        assertFalse(registry.peekUsable(req, usable))
        assertNull(registry.consume(req, usable))
        assertTrue(5L !in registry.readyEntryIds())

        // URL expires 已过期（秒级与毫秒级时间戳）均判不可复用；未来时间可用。
        assertTrue(isPreloadUrlExpired("https://cdn.example.test/a.mp3?expires=1000", nowMs = now))
        assertTrue(isPreloadUrlExpired("https://cdn.example.test/a.mp3?expires=${now + 5_000}", nowMs = now))
        assertFalse(isPreloadUrlExpired("https://cdn.example.test/a.mp3?expires=${(now + 60_000) / 1000}", nowMs = now))
        assertFalse(isPreloadUrlExpired("https://cdn.example.test/a.mp3?token=abc", nowMs = now))
    }

    @Test
    fun `过期刷新闸门同代首次401或403放行且第二次拒绝`() {
        val gate = ExpiredUrlRefreshGate()
        assertFalse(gate.shouldRefresh(1L, PlaybackErrorKind.NETWORK, 500), "非 401/403 不触发")
        assertTrue(gate.shouldRefresh(1L, PlaybackErrorKind.RIGHTS_OR_PREVIEW, 403))
        assertFalse(gate.shouldRefresh(1L, PlaybackErrorKind.RIGHTS_OR_PREVIEW, 403), "同 generation 最多 1 次")
        assertFalse(gate.shouldRefresh(1L, PlaybackErrorKind.ADDRESS_EXPIRED, 0))
        assertTrue(gate.shouldRefresh(2L, PlaybackErrorKind.ADDRESS_EXPIRED, 0), "新 generation 重新放行")
        gate.reset()
        assertTrue(gate.shouldRefresh(2L, PlaybackErrorKind.NETWORK, 401))
    }
}
