package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * K6.28-C2：预检双参考码率公式边界与 HTTP 200 + Content-Length 覆盖率集成测试。
 *
 * 全部使用纯函数与 Ktor MockEngine，不触真实网络；验证「54.5s 残曲仍硬拒」
 * 与「LAME V0 平均 180kbps 完整曲不误杀」同时成立。
 */
class K628PreflightCoverageTest {

    /** 调用纯函数并简化断言样板。 */
    private fun assess(
        totalBytes: Long,
        expectedDurationMs: Long,
        quality: String,
        declaredBitrateKbps: Int?,
    ): DurationCoverageAssessment = evaluateDurationCoverage(
        totalBytes = totalBytes,
        expectedDurationMs = expectedDurationMs,
        quality = quality,
        declaredBitrateKbps = declaredBitrateKbps,
        isLossless = false,
        container = "mp3",
    )

    @Test
    fun `C2_1_2_18MB标称320k对215秒按128k下限仍硬拒且文案写明保守口径`() {
        val result = assess(2_180_000L, 215_000L, "320k", 320)
        assertTrue(result.rejectAsPreview)
        assertEquals(136_250L, result.impliedDurationMs)
        assertTrue(result.reason.orEmpty().contains("保守 128k 下限"), result.reason.orEmpty())
    }

    @Test
    fun `C2_2_215秒平均180kbps完整曲标称320k不被误杀`() {
        val bytes = 4_837_500L // 215s * 180kbps / 8
        listOf(320, null).forEach { declared ->
            val result = assess(bytes, 215_000L, "320k", declared)
            assertFalse(result.rejectAsPreview, "declared=$declared 的 VBR 完整曲不得硬拒")
            assertEquals(302_343L, result.impliedDurationMs ?: -1L)
            assertTrue((result.hardCoverage ?: 0.0) >= 0.70)
        }
    }

    @Test
    fun `C2_3_215秒平均192kbps标称192k通过硬拒且非outlier`() {
        val bytes = 5_160_000L // 215s * 192kbps / 8
        val result = assess(bytes, 215_000L, "192k", 192)
        assertFalse(result.rejectAsPreview)
        assertFalse(result.durationOutlier)
        assertEquals(1.0, result.coverage ?: -1.0, 0.001)
    }

    @Test
    fun `C2_4_30秒192kbps对120秒按128k下限推算45秒硬拒`() {
        val result = assess(720_000L, 120_000L, "192k", 192)
        assertTrue(result.rejectAsPreview)
        assertEquals(45_000L, result.impliedDurationMs)
        assertEquals(0.375, result.hardCoverage ?: -1.0, 0.001)
    }

    @Test
    fun `C2_5_HTTP200带ContentLength无ContentRange仍参与覆盖率计算`() {
        val head = ByteArray(64) { 0x49 }
        head[1] = 0x44 // 'D'
        head[2] = 0x33 // '3'，构成合法 ID3 magic
        val engine = MockEngine {
            respond(
                content = head,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentLength, "2180000"),
            )
        }
        val probe = KtorStreamPreflightProbe(HttpClient(engine), timeoutMillis = 2_000L)
        val check = runBlocking { probe.probe("https://cdn.example.com/song.mp3", emptyMap(), 215_000L, 2_000L) }
        assertTrue(check.ok)
        assertEquals(2_180_000L, check.contentLength)
        assertEquals(null, check.contentRangeTotalBytes, "HTTP 200 无 Content-Range，总长由 Content-Length 提供")
        assertFalse(check.lengthUnverified, "HTTP 200 + Content-Length 已验证总长，不得当 chunked 跳过")
        val coverage = evaluateDurationCoverage(
            totalBytes = check.contentRangeTotalBytes ?: check.contentLength,
            expectedDurationMs = 215_000L,
            quality = "320k",
            declaredBitrateKbps = 320,
            isLossless = false,
            container = check.container,
            lengthUnverified = check.lengthUnverified,
        )
        assertTrue(coverage.rejectAsPreview, "HTTP 200 Content-Length 已知时仍须拦截 54.5s 残曲")
    }

    @Test
    fun `C2_6_调度器将双口径覆盖率写入attempt明细`() {
        val spec = AggregateBackendSpec(
            sourceId = "stellarwave-aggregate",
            backendId = "coverage-dual",
            platform = AggregatePlatform.Netease,
            priority = 1,
            qualitySupport = setOf("128k", "192k", "320k"),
            timeout = 6_000.milliseconds,
            upstreamKey = "u-coverage-dual",
        )
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec),
            config = AggregateSchedulerConfig(totalBudgetMs = 6_000L),
            preflight = object : StreamPreflightProbe {
                override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                    StreamPreflightResult(ok = true, container = "mp3", httpStatus = 206, contentLength = 4_837_500L)
            },
        ) { _, _, _ ->
            AggregateBackendOutcome.Success(
                url = "https://cdn.example.com/a.mp3",
                declaredQuality = "320k",
                declaredBitrateKbps = 320,
            )
        }
        val result = runBlocking {
            scheduler.resolve(
                AggregateResolveRequest(
                    sourceId = "stellarwave-aggregate",
                    platform = AggregatePlatform.Netease,
                    songId = "123",
                    requestedQuality = "320k",
                    durationMs = 215_000L,
                    totalBudgetMs = 6_000L,
                ),
            )
        }
        assertTrue(result is AggregateResolutionResult.Success, "VBR 180kbps 完整曲应胜出：$result")
        val attempt = result.audio.attempts.single()
        assertEquals(0.563, attempt.durationCoverage ?: -1.0, 0.001, "软覆盖率按 320k 档记录")
        assertEquals(1.407, attempt.hardDurationCoverage ?: -1.0, 0.001, "硬拒覆盖率按 128k 地板记录")
    }
}
