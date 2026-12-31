package org.feeluown.mobile.provider.core.aggregate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * K6.29-C1/C2/C3：聚合调度器首批批次、半开互斥与节流、全败确定性归类测试。
 *
 * 全部使用显式可控虚拟时钟 `nowMillis = { now }` + fake executor，不触真实网络、不依赖真实 sleep；
 * 避免 runTest 自动推进时钟影响冷却/半开节流判定。驱动真实 [AggregateBackendScheduler]。
 */
class K629AggregateSchedulerHealthTest {

    /** 跨端协程计数器（不依赖 JVM Atomic，desktop/host 双端一致）。 */
    private class ConcurrentCounter {
        private val mutex = Mutex()
        private var current = 0
        private var peakValue = 0

        suspend fun increment(): Int = mutex.withLock {
            current++
            if (current > peakValue) peakValue = current
            current
        }

        suspend fun decrement() = mutex.withLock { current-- }

        suspend fun get(): Int = mutex.withLock { current }

        suspend fun peak(): Int = mutex.withLock { peakValue }
    }

    /** 构造单后端 spec（平台/优先级/上游键可覆盖）。 */
    private fun spec(
        backendId: String,
        priority: Int = 10,
        upstreamKey: String = "u-$backendId",
        platform: AggregatePlatform = AggregatePlatform.QQMusic,
    ) = AggregateBackendSpec(
        sourceId = "stellarwave-aggregate",
        backendId = backendId,
        platform = platform,
        priority = priority,
        qualitySupport = setOf("320k"),
        timeout = 5_000.milliseconds,
        upstreamKey = upstreamKey,
    )

    /** 构造解析请求（默认带三平台 ID，覆盖多平台候选用例）。 */
    private fun request(allowed: Set<String> = emptySet()) = AggregateResolveRequest(
        sourceId = "stellarwave-aggregate",
        platform = AggregatePlatform.QQMusic,
        songId = "0039MnYb0qxYhV",
        requestedQuality = "320k",
        durationMs = 269_000L,
        totalBudgetMs = 5_000L,
        allowedBackendIds = allowed,
        platformIds = mapOf(
            AggregatePlatform.QQMusic to "0039MnYb0qxYhV",
            AggregatePlatform.Netease to "347230",
            AggregatePlatform.Kugou to "K001",
        ),
    )

    /** 构造成功结果（HTTPS 公网地址，不触发 DNS 策略）。 */
    private fun success() = AggregateBackendOutcome.Success(
        url = "https://cdn.example.com/a.mp3",
        declaredQuality = "320k",
        declaredBitrateKbps = 320,
    )

    @Test
    fun `同平台不同upstreamKey的高优先级快源首批并发不被低优先级其他平台挤走`() = runBlocking {
        var now = 1_000L
        val startTimes = LinkedHashMap<String, Long>()
        val scheduler = AggregateBackendScheduler(
            specs = listOf(
                spec("vkeys-v3-tx", priority = 10, upstreamKey = "vkeys-api"),
                spec("xunhuisi-qq", priority = 15, upstreamKey = "xunhuisi-store"),
                spec("bileizhen-wy", priority = 30, upstreamKey = "bileizhen-top", platform = AggregatePlatform.Netease),
                spec("xinghai-kg", priority = 60, upstreamKey = "xinghai-kxwa-kg", platform = AggregatePlatform.Kugou),
                spec("xinghai-wy", priority = 60, upstreamKey = "xinghai-kxwa-wy", platform = AggregatePlatform.Netease),
            ),
            config = AggregateSchedulerConfig(maxConcurrent = 3, staggerDelayMs = 2_000L, maxTotalConcurrent = 5),
            nowMillis = { now },
        ) { backend, _, _ ->
            // 不在 executor 内推进共享虚拟时钟：首批并发的多个协程会交叉观测到不同的 now。
            startTimes[backend.backendId] = now
            if (backend.backendId == "xunhuisi-qq") {
                success()
            } else {
                AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "慢源挂起")
            }
        }
        val result = scheduler.resolve(request())
        assertTrue(result is AggregateResolutionResult.Success, "首批快源应胜出：$result")
        assertEquals("xunhuisi-qq", result.audio.backendId)
        assertEquals(listOf("vkeys-v3-tx", "xunhuisi-qq", "bileizhen-wy"), startTimes.keys.toList())
        assertTrue(startTimes.values.all { it == 1_000L }, "首批 3 个候选必须同时启动：$startTimes")
        assertFalse("xinghai-kg" in startTimes, "快源胜出后低优先级第二批从未启动")
        assertFalse("xinghai-wy" in startTimes)
    }

    @Test
    fun `并发10个请求同时遇到全冷却时半开探测在飞严格不超过1个`() = runBlocking {
        var now = 1_000L
        val calls = ConcurrentCounter()
        val inFlight = ConcurrentCounter()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var armed = false
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("flaky")),
            nowMillis = { now },
        ) { _, _, _ ->
            calls.increment()
            if (!armed) {
                return@AggregateBackendScheduler AggregateBackendOutcome.Failure(
                    AggregateFailureKind.Timeout, "预热失败",
                )
            }
            inFlight.increment()
            entered.complete(Unit)
            try {
                release.await()
                success()
            } finally {
                inFlight.decrement()
            }
        }
        repeat(3) { assertTrue(scheduler.resolve(request()) is AggregateResolutionResult.Failure) }
        assertEquals(3, calls.get())
        val cooled = scheduler.healthSnapshot().single()
        assertNotNull(cooled.cooldownUntil)
        assertEquals(-1L, cooled.lastHalfOpenAtMs, "首次冷却前未做过半开（-1L 哨兵）")

        armed = true
        coroutineScope {
            val jobs = List(10) { launch { scheduler.resolve(request()) } }
            // 在半开探测仍阻塞时断言名额占用；不能等 10 个请求全部 join 后再断言（成功后名额已释放）。
            entered.await()
            assertEquals(1, inFlight.get(), "10 个并发请求同时全冷却时只允许 1 个半开探测真实进入 executor")
            assertEquals(1, inFlight.peak())
            assertTrue(scheduler.healthSnapshot().single().halfOpenInFlight, "半开在飞期间名额必须保持占用")
            assertTrue(scheduler.healthSnapshot().single().lastHalfOpenAtMs == 1_000L, "仅首次半开放行记录时间")
            release.complete(Unit)
            jobs.forEach { it.join() }
        }
        assertEquals(4, calls.get())
        assertFalse(scheduler.healthSnapshot().single().halfOpenInFlight, "半开成功后释放名额")
        assertEquals(AggregateHealthStatus.Healthy, scheduler.healthSnapshot().single().healthStatus)
    }

    @Test
    fun `半开失败后8秒节流窗口内再次请求不立即重探且窗口到期后再允许`() = runBlocking {
        var now = 1_000L
        val calls = ConcurrentCounter()
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("flaky")),
            nowMillis = { now },
        ) { _, _, _ ->
            calls.increment()
            AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端请求超时")
        }
        repeat(3) { scheduler.resolve(request()) }
        assertEquals(3, calls.get())
        val firstProbeAt = now
        // 首次半开：lastHalfOpenAtMs=-1L（从未半开），立即放行 1 次。
        scheduler.resolve(request())
        assertEquals(4, calls.get())
        val health = scheduler.healthSnapshot().single()
        assertEquals(firstProbeAt, health.lastHalfOpenAtMs)
        assertTrue(health.lastHalfOpenAtMs == firstProbeAt, "失败后绝不能把 lastHalfOpenAtMs 归零")
        assertFalse(health.halfOpenInFlight)

        // 节流窗口内连续请求不得再硬闯故障上游。
        now = firstProbeAt + 7_999L
        val throttled = scheduler.resolve(request())
        assertEquals(4, calls.get())
        assertTrue(calls.get() == 4, "8s 节流窗口内不得再次半开")
        assertEquals(AggregateFailureKind.Network, (throttled as AggregateResolutionResult.Failure).failure.failureKind)
        assertFalse(throttled.failure.message.contains("过于频繁"))

        // 窗口到期后允许下一次半开。
        now = firstProbeAt + 8_000L
        scheduler.resolve(request())
        assertEquals(5, calls.get())
        assertTrue(calls.get() == 5, "节流窗口到期后允许下一次半开")
        assertEquals(firstProbeAt + 8_000L, scheduler.healthSnapshot().single().lastHalfOpenAtMs)
    }

    @Test
    fun `半开探测结果为PreviewOnly时也释放halfOpenInFlight且不冷却后端`() = runBlocking {
        var now = 1_000L
        val calls = ConcurrentCounter()
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("preview")),
            nowMillis = { now },
        ) { _, _, _ ->
            val call = calls.increment()
            if (call <= 3) {
                AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端请求超时")
            } else {
                AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "试听片段")
            }
        }
        repeat(3) { scheduler.resolve(request()) }
        val cooled = scheduler.healthSnapshot().single()
        val originalCooldown = cooled.cooldownUntil
        assertNotNull(originalCooldown)
        scheduler.resolve(request())
        val afterPreview = scheduler.healthSnapshot().single()
        assertFalse(afterPreview.halfOpenInFlight, "PreviewOnly 也必须释放半开名额")
        assertEquals(3, afterPreview.consecutiveFailures, "PreviewOnly 不增加连续失败")
        assertEquals(originalCooldown, afterPreview.cooldownUntil)
        assertTrue(originalCooldown == afterPreview.cooldownUntil, "PreviewOnly 不刷新冷却")
        assertEquals(4, calls.get())
        now = afterPreview.lastHalfOpenAtMs + 8_000L
        scheduler.resolve(request())
        assertEquals(5, calls.get())
        assertFalse(scheduler.healthSnapshot().single().halfOpenInFlight)
    }

    @Test
    fun `冷却已到期项只有一个进入半开其余等待结果`() = runBlocking {
        var now = 1_000L
        val started = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var armed = false
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("fast", priority = 10), spec("slow", priority = 20)),
            nowMillis = { now },
        ) { backend, _, _ ->
            if (!armed) {
                return@AggregateBackendScheduler AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "预热失败")
            }
            started += backend.backendId
            entered.complete(Unit)
            release.await()
            if (backend.backendId == "fast") success()
            else AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "超时")
        }
        // 两个后端各连续失败 3 次进入冷却。
        repeat(3) {
            scheduler.resolve(request(allowed = setOf("fast")))
            scheduler.resolve(request(allowed = setOf("slow")))
        }
        assertNotNull(scheduler.healthSnapshot().first { it.backendId == "fast" }.cooldownUntil)
        assertNotNull(scheduler.healthSnapshot().first { it.backendId == "slow" }.cooldownUntil)
        armed = true
        // 冷却全部到期。
        now += 12_100L
        coroutineScope {
            val resolving = launch { scheduler.resolve(request()) }
            entered.await()
            assertEquals(listOf("fast"), started)
            assertTrue(started == listOf("fast"), "冷却到期项只放行优先级最高的 1 个半开候选")
            val snapshot = scheduler.healthSnapshot()
            assertTrue(snapshot.first { it.backendId == "fast" }.halfOpenInFlight)
            assertFalse(snapshot.first { it.backendId == "slow" }.halfOpenInFlight)
            release.complete(Unit)
            resolving.join()
        }
        assertFalse(scheduler.healthSnapshot().first { it.backendId == "fast" }.halfOpenInFlight)
    }

    @Test
    fun `竞速全败汇总确定性_全EmptyResult加PreviewOnly随机完成顺序恒为EmptyResult`() = runBlocking {
        var now = 1_000L
        val ids = listOf("a", "b", "c", "d", "e")
        val specs = ids.map { spec(it, priority = ids.indexOf(it) + 1) }
        val kinds = listOf(
            AggregateFailureKind.EmptyResult,
            AggregateFailureKind.PreviewOnly,
            AggregateFailureKind.EmptyResult,
            AggregateFailureKind.PreviewOnly,
            AggregateFailureKind.PreviewOnly,
        )
        for (seed in 0 until 20) {
            val order = kinds.indices.sortedBy { ((it * 7 + seed * 3) % 11) }
            val scheduler = AggregateBackendScheduler(
                specs = specs,
                config = AggregateSchedulerConfig(maxConcurrent = 3, maxTotalConcurrent = 5, staggerDelayMs = 500L),
                nowMillis = { now },
            ) { backend, _, _ ->
                val idx = ids.indexOf(backend.backendId)
                // 用显式虚拟时钟步进模拟乱序完成，避免真实 sleep。
                now += (order.indexOf(idx) * 10L + 1L)
                AggregateBackendOutcome.Failure(kinds[idx], "line-${backend.backendId}")
            }
            val result = scheduler.resolve(request()) as AggregateResolutionResult.Failure
            assertEquals(AggregateFailureKind.EmptyResult, result.failure.failureKind)
            assertTrue(result.failure.failureKind == AggregateFailureKind.EmptyResult, "第 $seed 轮汇总应恒为 EmptyResult")
            assertEquals(5, result.failure.attempts.size)
            assertTrue(result.failure.attempts.size == 5, "必须保留全部 5 条原始尝试明细")
            assertEquals(AggregatePlaybackFailure.SONG_NOT_FOUND, result.failure.playbackFailure)
            now = 1_000L
        }
    }

    @Test
    fun `竞速全败汇总确定性_混合RateLimited与Timeout为Timeout且全RateLimited才RateLimited`() = runBlocking {
        var now = 1_000L
        val mixedSpecs = listOf(spec("r", 1), spec("t1", 2), spec("t2", 3), spec("t3", 4), spec("t4", 5))
        val mixed = AggregateBackendScheduler(
            specs = mixedSpecs,
            config = AggregateSchedulerConfig(maxConcurrent = 3, maxTotalConcurrent = 5, staggerDelayMs = 500L),
            nowMillis = { now },
        ) { backend, _, _ ->
            val kind = if (backend.backendId == "r") AggregateFailureKind.RateLimited else AggregateFailureKind.Timeout
            AggregateBackendOutcome.Failure(kind, "failure-${backend.backendId}")
        }
        val mixedResult = mixed.resolve(request()) as AggregateResolutionResult.Failure
        assertEquals(AggregateFailureKind.Timeout, mixedResult.failure.failureKind)
        assertEquals(AggregatePlaybackFailure.NETWORK_TIMEOUT, mixedResult.failure.playbackFailure)

        val allLimited = AggregateBackendScheduler(
            specs = listOf(spec("r1", 1), spec("r2", 2)),
            config = AggregateSchedulerConfig(maxConcurrent = 2, maxTotalConcurrent = 2),
            nowMillis = { now },
        ) { _, _, _ -> AggregateBackendOutcome.Failure(AggregateFailureKind.RateLimited, "429") }
        val limitedResult = allLimited.resolve(request()) as AggregateResolutionResult.Failure
        assertEquals(AggregateFailureKind.RateLimited, limitedResult.failure.failureKind)
        assertEquals(AggregatePlaybackFailure.RATE_LIMITED, limitedResult.failure.playbackFailure)
    }

    @Test
    fun `全冷却非限流返回Network而不是RateLimited`() = runBlocking {
        var now = 1_000L
        val calls = ConcurrentCounter()
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("flaky")),
            nowMillis = { now },
        ) { _, _, _ ->
            calls.increment()
            AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端请求超时")
        }
        repeat(3) { scheduler.resolve(request()) }
        // 首次半开（从未半开过，lastHalfOpenAtMs=-1L）失败后进入 8s 节流窗口。
        scheduler.resolve(request())
        val before = calls.get()
        assertEquals(4, before)
        now += 1_000L
        val result = scheduler.resolve(request()) as AggregateResolutionResult.Failure
        assertEquals(before, calls.get())
        assertTrue(calls.get() == before, "8s 节流内的全冷却请求不进入上游")
        assertEquals(AggregateFailureKind.Network, result.failure.failureKind)
        assertEquals(AggregatePlaybackFailure.SOURCE_UNAVAILABLE, result.failure.playbackFailure)
        assertFalse(result.failure.message.contains("过于频繁"), result.failure.message)
        assertFalse(result.failure.message.contains("处于限流冷却中"), result.failure.message)
    }
}
