package org.feeluown.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.27-C1 包 C 纯 JVM 测试：真实驱动 `PlaybackPreloadRegistry` + `PreloadWindowController`。
 *
 * 覆盖单 MediaItem 时间线收口后的关键策略：
 * - 预载失败/就绪队列项集合随注册表发布；
 * - 首项命中已就绪预载直接消费、不重新解析；
 * - 起播接管在途预载 Deferred 共享同一次上游解析；
 * - 旧 generation 回调与不可用预载被拒绝；
 * - SINGLE ↔ QUEUE 反复切换保留统计，同一无源项总尝试次数不超过上限。
 */
class K627PlaybackTimelineStrategyTest {

    private data class FakePrepared(
        val entryId: Long,
        val backendId: String = "xunhuisi-qq",
        val upstreamKey: String? = null,
        val lineAttemptKey: String? = null,
        val isSmartReplacement: Boolean = false,
        val replacementId: String? = null,
    )

    private fun request(entryId: Long, partIndex: Int? = null) = PlaybackRequest(
        track = MusicTrack(
            id = "track-$entryId",
            title = "曲目$entryId",
            artists = "歌手",
            album = "专辑",
            source = "netease",
            sourceType = TrackSourceType.Provider,
        ),
        queueEntryId = entryId,
        requestedPartIndex = partIndex,
    )

    @Test
    fun `预载第2第3首失败第4首就绪时注册表发布对应队列项集合`() = runTest {
        val registry = PlaybackPreloadRegistry<FakePrepared>()
        val window = listOf(request(2), request(3), request(4))
        registry.registerWindow(token = 1L, requests = window)
        val controller = PreloadWindowController(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                if (id in 2L..3L) throw CrossProviderPlaybackFailure(attempts = emptyList()) else FakePrepared(id)
            },
            onReady = { token, req, prepared -> registry.onReady(token, 1L, req, prepared) },
            onPreloadFailed = { token, req, _ -> registry.onPreloadFailed(token, 1L, req) },
            requestKeyOf = { registry.keyOf(it) },
        )
        controller.reset(token = 1L, requests = window, autoStart = true)
        advanceUntilIdle()

        assertEquals(setOf(2L, 3L), registry.failedEntryIds(), "第 2、3 首失败必须进入 failed 集合")
        assertEquals(setOf(4L), registry.readyEntryIds(), "第 4 首就绪必须进入 ready 集合")
    }

    @Test
    fun `新计划首项命中就绪预载直接消费且不重新解析`() = runTest {
        var resolveCalls = 0
        val registry = PlaybackPreloadRegistry<FakePrepared>()
        val controller = PreloadWindowController(
            scope = this,
            resolveAndPrepare = { req ->
                resolveCalls += 1
                FakePrepared(req.queueEntryId!!)
            },
            onReady = { token, req, prepared -> registry.onReady(token, 1L, req, prepared) },
            requestKeyOf = { registry.keyOf(it) },
        )
        val window = listOf(request(2), request(3))
        registry.registerWindow(1L, window)
        controller.reset(1L, window, autoStart = true)
        advanceUntilIdle()
        assertEquals(2, resolveCalls)
        assertEquals(setOf(2L, 3L), registry.readyEntryIds())

        // 新 Plan first=3（第 2 首已在窗口外被清理，第 3 首仍保留）：消费就绪预载不得重新解析。
        val newPlan = PlaybackPlan(generation = 2L, requests = listOf(request(3), request(4)))
        registry.retainWindow(newPlan)
        assertEquals(setOf(3L), registry.readyEntryIds(), "窗口外第 2 首预载应被清理，第 3 首保留")
        val cached = registry.consume(request(3)) { prepared, req -> prepared.entryId == req.queueEntryId }
        assertNotNull(cached)
        assertEquals(3L, cached.entryId)
        assertEquals(2, resolveCalls, "消费就绪预载不得重新调用 resolve")
        assertTrue(registry.readyEntryIds().isEmpty(), "预载被消费后不再出现在 ready 集合")
        assertNull(registry.consume(request(3)) { _, _ -> true }, "同一预载只能消费一次")
    }

    @Test
    fun `在途预载被提前起播接管时共享同一 Deferred 且解析次数为 1`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val attempts = mutableMapOf<Long, Int>()
        val registry = PlaybackPreloadRegistry<FakePrepared>()
        val controller = PreloadWindowController(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attempts[id] = (attempts[id] ?: 0) + 1
                if (id == 5L) gate.await()
                FakePrepared(id)
            },
            onReady = { token, req, prepared -> registry.onReady(token, 1L, req, prepared) },
            requestKeyOf = { registry.keyOf(it) },
        )
        val window = listOf(request(5))
        registry.registerWindow(1L, window)
        controller.reset(1L, window, autoStart = true)
        advanceUntilIdle()
        assertEquals(1, attempts[5L], "第 5 首应处于在途预载挂起状态")

        // 模拟 playPlan(first=5)：先接管在途 Deferred 再停旧窗口，最后等待同一结果。
        val shared = controller.takeInFlight(registry.keyOf(request(5)))
        assertNotNull(shared, "在途预载必须可按 requestKey 接管")
        controller.stop()
        gate.complete(Unit)
        val prepared = shared.await()
        assertEquals(5L, prepared.entryId)
        assertEquals(1, attempts[5L], "接管在途预载后解析次数必须仍为 1，不得重复请求上游")
        assertNull(controller.takeInFlight(registry.keyOf(request(5))), "接管后登记表应已移除该键")
    }

    @Test
    fun `旧 generation 回调被拒绝且预载不进入当前窗口`() = runTest {
        val registry = PlaybackPreloadRegistry<FakePrepared>()
        registry.registerWindow(token = 2L, requests = listOf(request(4)))
        // 旧 token=1 的迟到成功/失败回调一律丢弃。
        assertFalse(registry.onReady(1L, 2L, request(4), FakePrepared(4)), "旧 generation onReady 必须被拒绝")
        assertFalse(registry.onPreloadFailed(1L, 2L, request(4)), "旧 generation onPreloadFailed 必须被拒绝")
        assertTrue(registry.readyEntryIds().isEmpty())
        assertTrue(registry.failedEntryIds().isEmpty())
        // 当前 generation 正常接纳。
        assertTrue(registry.onReady(2L, 2L, request(4), FakePrepared(4)))
        assertEquals(setOf(4L), registry.readyEntryIds())
    }

    @Test
    fun `预载可用性校验拒绝排除后端与续播位置请求`() {
        val plain = request(4)
        assertTrue(
            isPreloadReusableForRequest(
                request = plain,
                backendId = "xunhuisi-qq",
                upstreamKey = "xunhuisi-qq",
                lineAttemptKey = "line-1",
                isSmartReplacement = false,
                replacementId = null,
            ),
        )
        // 排除命中预载后端：不得复用，必须重新解析。
        val excluded = plain.copy(excludedBackendKeys = setOf("xunhuisi-qq"))
        assertFalse(
            isPreloadReusableForRequest(excluded, "xunhuisi-qq", "xunhuisi-qq", "line-1", false, null),
        )
        // 排除命中线路实例键同样不复用。
        val excludedLine = plain.copy(excludedBackendKeys = setOf("line-1"))
        assertFalse(
            isPreloadReusableForRequest(excludedLine, "xunhuisi-qq", "xunhuisi-qq", "line-1", false, null),
        )
        // 续播位置 > 0 或手动替换选择：缓存预载从 0 开始，不得复用。
        assertFalse(
            isPreloadReusableForRequest(plain.copy(startPositionMs = 15_000L), "xunhuisi-qq", null, null, false, null),
        )
        assertFalse(
            isPreloadReusableForRequest(
                plain.copy(resolveOnlySelectedReplacement = true),
                "xunhuisi-qq",
                null,
                null,
                false,
                null,
            ),
        )
        // 排除候选命中替换结果：不得复用。
        val excludedCandidate = plain.copy(excludedCandidateTrackIds = setOf("replacement-9"))
        assertFalse(
            isPreloadReusableForRequest(
                excludedCandidate,
                "xunhuisi-qq",
                null,
                null,
                isSmartReplacement = true,
                replacementId = "replacement-9",
            ),
        )
    }

    @Test
    fun `SINGLE 与 QUEUE 反复切换十次同一无源项总尝试次数不超过上限`() = runTest {
        val attempts = mutableMapOf<Long, Int>()
        val controller = PreloadWindowController(
            scope = this,
            resolveAndPrepare = { req ->
                val id = req.queueEntryId!!
                attempts[id] = (attempts[id] ?: 0) + 1
                if (id == 2L) throw CrossProviderPlaybackFailure(attempts = emptyList()) else FakePrepared(id)
            },
            onReady = { _, _, _ -> },
            maxAttemptsPerEntry = 2,
        )
        val window = listOf(request(2), request(3))
        controller.reset(token = 9L, requests = window, autoStart = true)
        advanceUntilIdle()
        assertEquals(1, attempts[2L])
        assertEquals(1, attempts[3L])

        repeat(10) {
            // 切 SINGLE：清窗口与在途，但保留尝试统计（Service 不再调用 reset 清零）。
            controller.clearWindowAndCancelInFlight()
            // 切回 QUEUE：保留统计替换窗口。
            controller.updateWindowPreservingStats(9L, window)
            advanceUntilIdle()
        }

        assertEquals(2, attempts[2L], "无源项总尝试次数不得超过 maxAttemptsPerEntry=2，不得随切换无限重试")
        assertEquals(1, attempts[3L], "已就绪项不得因模式切换重复解析")
    }
}
