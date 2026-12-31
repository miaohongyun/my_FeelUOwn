package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * K6.27-A3 包 A 必写测试：时长覆盖率残曲门禁、软降级、重定向非法 Location 快速失败。
 *
 * 全部复用 fake executor / fake preflight probe 与虚拟时钟，不触真实网络；
 * 覆盖 plan A3 的 7 类场景，特别验证「128k 完整曲不被误杀」与「VBR 320k 不被误杀」。
 */
class K627PreflightDurationGateTest {

    /** 构造测试用后端声明。 */
    private fun spec(
        backendId: String,
        priority: Int = 10,
        qualitySupport: Set<String> = setOf("320k", "192k", "128k"),
        timeoutMs: Long = 6_000L,
        upstreamKey: String = backendId,
    ) = AggregateBackendSpec(
        sourceId = "stellarwave-aggregate",
        backendId = backendId,
        platform = AggregatePlatform.Netease,
        priority = priority,
        qualitySupport = qualitySupport,
        timeout = timeoutMs.milliseconds,
        upstreamKey = upstreamKey,
    )

    /** 构造测试用解析请求。 */
    private fun request(
        quality: String = "320k",
        durationMs: Long = 215_000L,
        totalBudgetMs: Long = 6_000L,
    ) = AggregateResolveRequest(
        sourceId = "stellarwave-aggregate",
        platform = AggregatePlatform.Netease,
        songId = "28815250",
        requestedQuality = quality,
        durationMs = durationMs,
        totalBudgetMs = totalBudgetMs,
    )

    /** 构造测试用后端成功输出。 */
    private fun success(bitrate: Int? = 320, size: Long? = 12_087_507L, lossless: Boolean = false) =
        AggregateBackendOutcome.Success(
            url = "https://m701.music.126.net/2026/a.mp3?vkey=SECRET",
            declaredQuality = if (lossless) "flac" else "320k",
            declaredBitrateKbps = bitrate,
            declaredSizeBytes = size,
            isLosslessClaim = lossless,
        )

    /** 固定返回指定总长与容器、ok 的 fake probe。 */
    private fun probeOf(
        totalBytes: Long?,
        container: String = "mp3",
        lengthUnverified: Boolean = false,
    ) = object : StreamPreflightProbe {
        override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
            StreamPreflightResult(
                ok = true,
                container = container,
                httpStatus = 206,
                contentLength = totalBytes,
                contentRangeTotalBytes = totalBytes,
                lengthUnverified = lengthUnverified,
            )
    }

    @Test
    fun `纯函数单位校验_2_18MB按保守128k下限推算136_25秒并硬拒`() {
        // K6.28-C1：旧断言按 320k 推算 54_500ms 已过时——硬拒改为按保守 128k 地板推算，
        // 既保留 54.5s@320k 残曲的硬拒能力，又避免 VBR 180kbps 完整曲被误杀。
        val assessment = evaluateDurationCoverage(
            totalBytes = 2_180_000L,
            expectedDurationMs = 215_000L,
            quality = "320k",
            declaredBitrateKbps = 320,
            isLossless = false,
            container = "mp3",
        )
        assertEquals(136_250L, assessment.impliedDurationMs, "2180000*8/128 = 136250ms，单位必须是毫秒")
        assertEquals(0.6337, assessment.hardCoverage ?: -1.0, 0.001, "136.25/215=0.634<0.70 应硬拒")
        assertTrue(assessment.rejectAsPreview, "54.5s@320k 伪装残曲仍应硬拒")
        assertFalse(assessment.durationOutlier)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `A3_1_54_5秒残曲拦截为PreviewOnly且不冷却后端`() = runTest {
        val calls = AtomicInteger(0)
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("partial-54s", priority = 1, upstreamKey = "u-partial-54s")),
            config = AggregateSchedulerConfig(
                failureCooldownThreshold = 1,
                cooldownBaseMillis = 30_000L,
                totalBudgetMs = 6_000L,
            ),
            nowMillis = { testScheduler.currentTime },
            preflight = probeOf(2_180_000L),
        ) { _, _, _ ->
            calls.incrementAndGet()
            success(bitrate = 320, size = 2_180_000L)
        }
        val first = scheduler.resolve(request())
        assertTrue(first is AggregateResolutionResult.Failure, "54.5s 残曲不得胜出：$first")
        // K6.29-C3：全败汇总归 EmptyResult（原始 PreviewOnly 明细保留于 attempts）。
        assertEquals(AggregateFailureKind.EmptyResult, first.failure.failureKind)
        val attemptReason = first.failure.attempts.firstOrNull { it.failureKind == AggregateFailureKind.PreviewOnly }?.reason.orEmpty()
        assertTrue(attemptReason.contains("残曲"), "attempt reason 需区分残曲时长不足与低码率试听：$attemptReason")
        val health = scheduler.healthSnapshot().single()
        assertNull(health.cooldownUntil, "PreviewOnly 不冷却整个后端")
        assertEquals(0, health.consecutiveFailures)
        val second = scheduler.resolve(request())
        assertTrue(second is AggregateResolutionResult.Failure)
        assertEquals(2, calls.get(), "不冷却后端，下一次解析仍应尝试该后端")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `A3_2_30秒320k片段对240秒期望拦截为PreviewOnly`() = runTest {
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("partial-30s", priority = 1, upstreamKey = "u-partial-30s")),
            config = AggregateSchedulerConfig(totalBudgetMs = 6_000L),
            nowMillis = { testScheduler.currentTime },
            preflight = probeOf(1_200_000L),
        ) { _, _, _ -> success(bitrate = 320, size = 1_200_000L) }
        val result = scheduler.resolve(request(durationMs = 240_000L))
        assertTrue(result is AggregateResolutionResult.Failure)
        // K6.29-C3：全败汇总归 EmptyResult（原始 PreviewOnly 明细保留于 attempts）。
        assertEquals(AggregateFailureKind.EmptyResult, result.failure.failureKind)
        assertTrue(result.failure.attempts.any { it.failureKind == AggregateFailureKind.PreviewOnly })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `A3_3_诚实128k完整曲215秒不被误杀成为胜者`() = runTest {
        // 3_440_000 B @ 128kbps = 215_000ms，coverage=1.0。
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("honest-128k", priority = 1, upstreamKey = "u-honest-128k")),
            config = AggregateSchedulerConfig(totalBudgetMs = 6_000L),
            nowMillis = { testScheduler.currentTime },
            preflight = probeOf(3_440_000L),
        ) { _, _, _ -> success(bitrate = 128, size = 3_440_000L) }
        val result = scheduler.resolve(request(quality = "128k"))
        assertTrue(result is AggregateResolutionResult.Success, "诚实 128k 完整曲不得误杀：$result")
        assertEquals("honest-128k", result.audio.backendId)
        assertEquals(1.0, result.audio.attempts.single().durationCoverage ?: -1.0, 0.01)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `A3_4_VBR320k完整曲不误杀且存在非outlier硬胜者时优先选非outlier`() = runTest {
        // VBR 320k：7_520_000 B @ 320 = 188_000ms，coverage=0.874（通过硬门禁，且非 outlier）。
        val vbrOnly = AggregateBackendScheduler(
            specs = listOf(spec("vbr-ok", priority = 1, upstreamKey = "u-vbr-ok")),
            config = AggregateSchedulerConfig(totalBudgetMs = 6_000L),
            nowMillis = { testScheduler.currentTime },
            preflight = probeOf(7_520_000L),
        ) { _, _, _ -> success(bitrate = 320, size = 7_520_000L) }
        val vbrResult = vbrOnly.resolve(request())
        assertTrue(vbrResult is AggregateResolutionResult.Success, "VBR 320k coverage≈0.87 不得误杀：$vbrResult")

        // outlier（coverage=0.78）+ 非 outlier 硬胜者（coverage=1.0）：优先选非 outlier 硬胜者。
        val outlierBytes = (215_000L * 0.78 * 320 / 8).toLong() // 约 6_716_000 B
        val hardBytes = (215_000L * 1.0 * 320 / 8).toLong() // 8_600_000 B
        val dual = AggregateBackendScheduler(
            specs = listOf(
                spec("outlier", priority = 1, upstreamKey = "u-outlier"),
                spec("clean", priority = 2, upstreamKey = "u-clean"),
            ),
            config = AggregateSchedulerConfig(maxConcurrent = 2, totalBudgetMs = 6_000L, staggerDelayMs = 200L),
            nowMillis = { testScheduler.currentTime },
            preflight = object : StreamPreflightProbe {
                override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                    StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 9_600_000L)

                override suspend fun probe(
                    url: String,
                    headers: Map<String, String>,
                    expectedDurationMs: Long?,
                    timeoutMs: Long,
                ): StreamPreflightResult {
                    val total = if (url.contains("outlier")) outlierBytes else hardBytes
                    return StreamPreflightResult(
                        ok = true,
                        container = "mp3",
                        httpStatus = 206,
                        contentLength = total,
                        contentRangeTotalBytes = total,
                    )
                }
            },
        ) { backend, _, _ ->
            val total = if (backend.backendId == "outlier") outlierBytes else hardBytes
            success(bitrate = 320, size = total).copy(
                url = "https://m701.music.126.net/2026/${backend.backendId}.mp3?vkey=SECRET",
            )
        }
        val dualResult = dual.resolve(request())
        assertTrue(dualResult is AggregateResolutionResult.Success)
        assertEquals("clean", dualResult.audio.backendId, "非 outlier 硬胜者应优先于时长偏离 outlier")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `A3_5_lengthUnverified不做时长硬拒但仅作soft winner`() = runTest {
        val scheduler = AggregateBackendScheduler(
            specs = listOf(
                spec("chunked", priority = 1, upstreamKey = "u-chunked"),
                spec("verified", priority = 2, upstreamKey = "u-verified"),
            ),
            config = AggregateSchedulerConfig(maxConcurrent = 2, totalBudgetMs = 6_000L, staggerDelayMs = 200L),
            nowMillis = { testScheduler.currentTime },
            preflight = object : StreamPreflightProbe {
                override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                    StreamPreflightResult(ok = true, container = "mp3", httpStatus = 200)

                override suspend fun probe(
                    url: String,
                    headers: Map<String, String>,
                    expectedDurationMs: Long?,
                    timeoutMs: Long,
                ): StreamPreflightResult = if (url.contains("chunked")) {
                    StreamPreflightResult(ok = true, container = "mp3", httpStatus = 200, lengthUnverified = true)
                } else {
                    StreamPreflightResult(
                        ok = true,
                        container = "mp3",
                        httpStatus = 206,
                        contentLength = 8_600_000L,
                        contentRangeTotalBytes = 8_600_000L,
                    )
                }
            },
        ) { backend, _, _ ->
            if (backend.backendId == "chunked") {
                success(bitrate = 320).copy(
                    lengthUnverified = true,
                    url = "https://m701.music.126.net/2026/chunked.mp3?vkey=SECRET",
                )
            } else {
                success(bitrate = 320, size = 8_600_000L).copy(
                    url = "https://m701.music.126.net/2026/verified.mp3?vkey=SECRET",
                )
            }
        }
        val result = scheduler.resolve(request())
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("verified", result.audio.backendId, "硬胜者应优先于 lengthUnverified 软胜者")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `A3_6_declaredBitrate128即使请求320k档也按128推算不误杀`() = runTest {
        // 3_440_000 B @ 128 = 215_000ms，quality=320k 但 declared=128 → ref 取 128，coverage=1.0。
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec("low-bitrate-honest", priority = 1, upstreamKey = "u-low-honest")),
            config = AggregateSchedulerConfig(totalBudgetMs = 6_000L),
            nowMillis = { testScheduler.currentTime },
            preflight = probeOf(3_440_000L),
        ) { _, _, _ -> success(bitrate = 128, size = 3_440_000L) }
        val result = scheduler.resolve(request(quality = "320k"))
        assertTrue(result is AggregateResolutionResult.Success, "诚实低码率声明不得误杀：$result")
        assertEquals(1.0, result.audio.attempts.single().durationCoverage ?: -1.0, 0.01)
    }

    @Test
    fun `A3_7_重定向Location非法直接返回RedirectInvalid不原地空转`() {
        val engine = MockEngine { request ->
            if (request.url.toString().contains("bad-redirect")) {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "javascript:alert(1)"),
                )
            } else {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "ftp://cdn.example.com/x.mp3"))
            }
        }
        val probe = KtorStreamPreflightProbe(HttpClient(engine), timeoutMillis = 2_000L)
        val badScheme = kotlinx.coroutines.runBlocking {
            probe.probe("https://cdn.example.com/bad-redirect.mp3", emptyMap(), 215_000L, 2_000L)
        }
        assertFalse(badScheme.ok)
        assertEquals(StreamPreflightFailureKind.RedirectInvalid, badScheme.failureCategory)
        val ftpScheme = kotlinx.coroutines.runBlocking {
            probe.probe("https://cdn.example.com/ftp-redirect.mp3", emptyMap(), 215_000L, 2_000L)
        }
        assertFalse(ftpScheme.ok)
        assertNotNull(ftpScheme.failureCategory)
        assertEquals(StreamPreflightFailureKind.RedirectInvalid, ftpScheme.failureCategory)
    }
}
