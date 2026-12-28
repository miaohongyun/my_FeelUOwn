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
import kotlin.test.assertTrue

/**
 * K6.26-B：bileizhen 200 JSON `{url}` 兜底分支离线 fixture 测试。
 *
 * 覆盖：200 JSON url 明文 http 在审核 CDN 白名单内升级 HTTPS；私网/回环地址被 URL 策略拒绝；
 * 非 JSON 响应与缺 url 响应按失败分类返回，不伪造成功。
 */
class K626BileizhenJsonFallbackTest {

    private val spec = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.first { it.backendId == "bileizhen-wy" }

    private fun request() = AggregateResolveRequest(
        sourceId = ChineseAggregateBackendPool.SOURCE_ID,
        platform = AggregatePlatform.Netease,
        songId = "347230",
        requestedQuality = "320k",
        title = "晴天",
        artist = "周杰伦",
        durationMs = 269_000L,
    )

    private fun executorReturning(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        ChineseAggregateBackendPool.Executor(
            HttpClient(
                MockEngine {
                    respond(
                        body,
                        status,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            ),
        )

    /** 临时注入 DNS 解析器，确保离线测试不触发真实系统 DNS，并在结束时恢复原值。 */
    private fun <T> withTestDns(block: suspend () -> T): T = runBlocking {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5") }, 1_500L)
        try {
            block()
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun `200 JSON url 在审核 CDN 白名单内升级 HTTPS 并如实声明 320k`() {
        val outcome = withTestDns {
            executorReturning("""{"url":"http://m701.music.126.net/full-song.mp3"}""")
                .execute(spec, request(), "320k")
        }
        assertTrue(outcome is AggregateBackendOutcome.Success, "200 JSON 应解析成功：$outcome")
        assertEquals("https://m701.music.126.net/full-song.mp3", outcome.url)
        assertEquals(AggregatePlatform.Netease, outcome.resolvedPlatform)
        assertEquals("347230", outcome.sourceIdUsed)
        assertEquals("320k", outcome.declaredQuality)
        assertEquals(320, outcome.declaredBitrateKbps)
        assertTrue(outcome.note.contains("200 JSON url"), "note 应说明来自 200 JSON 分支：${outcome.note}")
    }

    @Test
    fun `200 JSON 指向回环地址时被 URL 策略拒绝`() {
        val outcome = withTestDns {
            executorReturning("""{"url":"http://127.0.0.1/private.mp3"}""")
                .execute(spec, request(), "320k")
        }
        assertTrue(outcome is AggregateBackendOutcome.Failure, "私网地址不得返回成功：$outcome")
        assertEquals(AggregateFailureKind.RejectedByPolicy, outcome.kind)
    }

    @Test
    fun `200 响应体不是 JSON url 时返回 HttpError 不伪造成功`() {
        val outcome = withTestDns {
            executorReturning("""<html>not json</html>""")
                .execute(spec, request(), "320k")
        }
        assertTrue(outcome is AggregateBackendOutcome.Failure, "非 JSON 响应不得返回成功：$outcome")
        assertEquals(AggregateFailureKind.HttpError, outcome.kind)
    }

    @Test
    fun `200 JSON 缺少有效 url 字段时返回 EmptyResult`() {
        val outcome = withTestDns {
            executorReturning("""{"code":0,"msg":"ok"}""")
                .execute(spec, request(), "320k")
        }
        assertTrue(outcome is AggregateBackendOutcome.Failure, "缺 url 不得返回成功：$outcome")
        assertEquals(AggregateFailureKind.EmptyResult, outcome.kind)
    }
}
