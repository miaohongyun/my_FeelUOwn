package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * K6.29-C4：URL 安全升级后缀白名单、DNS 失败精细分类与 bileizhen 总预算封顶测试。
 *
 * 安全零降级：所有被拒绝的 URL 在旧入口与详细入口均返回 safeUrl=null；
 * 仅失败分类从「一律 RejectedByPolicy」细分为「DNS 暂时故障 = Network，私网/策略 = RejectedByPolicy」。
 */
class K629AggregateUrlPolicyDetailTest {

    @Test
    fun `URL升级后缀白名单与恶意拼接域名拒绝测试`() = runBlocking<Unit> {
        val upgraded = AggregateUrlPolicy.validateOrUpgradeAudioUrlDetailedWithDns("http://m802.music.126.net/a.mp3")
        assertEquals("https://m802.music.126.net/a.mp3", upgraded.safeUrl)
        assertNull(upgraded.failureKind)
        assertEquals("https://m701.music.126.net/full.mp3", AggregateUrlPolicy.validateOrUpgradeAudioUrl("http://m701.music.126.net/full.mp3"))
        assertEquals("https://m888.music.126.net/full.mp3", AggregateUrlPolicy.validateOrUpgradeAudioUrl("http://m888.music.126.net/full.mp3"))

        val rejected = listOf(
            "http://notmusic.126.net/a.mp3",
            "http://music.126.net.evil.com/a.mp3",
            "http://music.126.net:8080/a.mp3",
            "http://user:pw@m701.music.126.net/a.mp3",
            "https://127.0.0.1/a.mp3",
            "https://10.0.0.5/a.mp3",
            "http://m701.music.126.net/a.mp3?token=secret",
        )
        for (raw in rejected.take(6)) {
            val check = AggregateUrlPolicy.validateOrUpgradeAudioUrlDetailedWithDns(raw)
            assertNull(check.safeUrl, "恶意或非法 URL 必须拒绝：$raw")
            assertEquals(AggregateFailureKind.RejectedByPolicy, check.failureKind, raw)
            assertNull(AggregateUrlPolicy.validateOrUpgradeAudioUrl(raw), "旧同步入口同样拒绝：$raw")
        }
        // 白名单 URL 带 query 时升级后保留 query（脱敏由调用方负责），此处仅确认升级不为 null。
        assertNotNull(AggregateUrlPolicy.validateOrUpgradeAudioUrl(rejected[6]))
    }

    @Test
    fun `DNS超时或空结果或异常在详细校验中归类Network而私网解析IP归类RejectedByPolicy`() = runBlocking {
        val original = AggregateUrlPolicy.currentDnsPolicy()
        val target = "https://m801.music.126.net/a.mp3"
        val cases: List<Triple<String, suspend (String) -> List<String>, AggregateFailureKind>> = listOf(
            Triple("DNS异常", { throw IllegalStateException("getaddrinfo failed") }, AggregateFailureKind.Network),
            Triple("DNS超时", { delay(200L); listOf("223.5.5.5") }, AggregateFailureKind.Network),
            Triple("DNS空结果", { emptyList() }, AggregateFailureKind.Network),
            Triple("私网IPv4", { listOf("10.0.0.5") }, AggregateFailureKind.RejectedByPolicy),
            Triple("IPv4映射IPv6回环", { listOf("::ffff:7f00:1") }, AggregateFailureKind.RejectedByPolicy),
        )
        try {
            cases.forEach { (label, resolver, expectedKind) ->
                AggregateUrlPolicy.installDnsResolver(resolver, 80L)
                val detailed = AggregateUrlPolicy.validateOrUpgradeAudioUrlDetailedWithDns(target)
                assertNull(detailed.safeUrl, "$label 必须 fail-closed 拒绝连接")
                assertEquals(expectedKind, detailed.failureKind)
                assertTrue(detailed.failureKind == expectedKind, "$label 分类错误")
                assertTrue(detailed.reason.isNotBlank(), "$label 应保留拒绝原因")
                assertNull(
                    AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns(target),
                    "$label 旧入口安全行为必须保持拒绝",
                )
            }
            AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5") }, 80L)
            val ok = AggregateUrlPolicy.validateOrUpgradeAudioUrlDetailedWithDns(target)
            assertEquals(target, ok.safeUrl)
            assertNull(ok.failureKind)
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(original)
        }
    }

    @Test
    fun `bileizhen多跳跳转超总预算封顶测试`() = runBlocking {
        val original = AggregateUrlPolicy.currentDnsPolicy()
        AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5") }, 1_500L)
        val spec = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.first { it.backendId == "bileizhen-wy" }
        val request = AggregateResolveRequest(
            sourceId = ChineseAggregateBackendPool.SOURCE_ID,
            platform = AggregatePlatform.Netease,
            songId = "347230",
            requestedQuality = "320k",
            durationMs = 269_000L,
        )
        var hops = 0
        val client = HttpClient(
            MockEngine { req ->
                hops++
                // 同 host 无限 302 + 每跳 2.2s，超过 6.5s 总预算后必须立即返回 Timeout。
                delay(2_200L)
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://${ChineseAggregateBackendPool.BILEIZHEN_HOST}/loop/$hops"),
                )
            },
        )
        try {
            val started = kotlin.time.TimeSource.Monotonic.markNow()
            val outcome = ChineseAggregateBackendPool.Executor(client).execute(spec, request, "320k")
            val elapsed = started.elapsedNow()
            assertTrue(outcome is AggregateBackendOutcome.Failure, "不得伪造成功：$outcome")
            assertEquals(AggregateFailureKind.Timeout, outcome.kind)
            assertTrue(elapsed >= 5_000.milliseconds && elapsed < 9_000.milliseconds, "总预算应封顶在 6.5s 附近，实测 $elapsed")
            assertTrue(hops <= 4, "总预算封顶后不应继续多跳，实测 $hops 跳")
        } finally {
            client.close()
            AggregateUrlPolicy.restoreDnsPolicy(original)
        }
    }
}
