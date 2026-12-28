package org.feeluown.mobile.provider.core.aggregate

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.24-G / K6.25-C8 网络安全测试：
 * DNS 解析后私网 IP 拦截（IPv4 + IPv6/ULA/链路本地/IPv4-mapped、混合记录、超时）、
 * RFC 相对重定向解析、受控重定向链与日志脱敏。
 */
class AggregateUrlPolicySecurityTest {

    @Test
    fun rejectsDomainResolvingToPrivateOrLinkLocalIpv4() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        val unsafeIps = listOf(
            "127.0.0.1", "10.0.0.5", "192.168.1.2", "169.254.169.254", "0.0.0.0",
            "100.64.0.1", "172.16.0.1", "224.0.0.1",
        )
        try {
            unsafeIps.forEach { ip ->
                AggregateUrlPolicy.installDnsResolver(
                    { host -> if (host == "cdn.example.com") listOf(ip) else emptyList() },
                    1_500L,
                )
                assertNotNull(
                    runBlocking {
                        AggregateUrlPolicy.apiRejectionReasonWithDns("https://cdn.example.com/api", setOf("cdn.example.com"))
                    },
                    "解析到 $ip 的域名必须被拒绝",
                )
                assertNull(
                    runBlocking { AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns("https://cdn.example.com/song.mp3") },
                    "解析到 $ip 的音频地址必须被拒绝",
                )
            }
            AggregateUrlPolicy.installDnsResolver({ listOf("104.16.1.2") }, 1_500L)
            assertNull(
                runBlocking {
                    AggregateUrlPolicy.apiRejectionReasonWithDns("https://cdn.example.com/api", setOf("cdn.example.com"))
                },
            )
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun rejectsDomainResolvingToUnsafeIpv6OrMixedRecords() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        val unsafe = listOf(
            "::1", "::", "fc00::1", "fd12::1", "fe80::1", "ff02::1", "::ffff:127.0.0.1", "::ffff:10.0.0.5",
        )
        try {
            unsafe.forEach { ip ->
                AggregateUrlPolicy.installDnsResolver({ listOf(ip) }, 1_500L)
                assertEquals(
                    true,
                    AggregateUrlPolicy.unsafeResolvedAddress(ip),
                    "IPv6 私网/回环/ULA/组播/IPv4-mapped 必须判危险：$ip",
                )
                assertNotNull(
                    runBlocking {
                        AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                    },
                    "解析到 $ip 必须拒绝",
                )
            }
            // 公网 IPv4 / IPv6 放行
            for (public in listOf("223.5.5.5", "2606:4700:4700::1111")) {
                AggregateUrlPolicy.installDnsResolver({ listOf(public) }, 1_500L)
                assertNull(
                    runBlocking {
                        AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                    },
                    "公网地址 $public 应放行",
                )
            }
            // 公网 + 私网混合记录按 fail-closed 拒绝
            AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5", "fd12::1") }, 1_500L)
            assertNotNull(
                runBlocking {
                    AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                },
                "混合记录含私网地址必须拒绝",
            )
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun dnsTimeoutDoesNotBlockAndFailsClosedForAudioRedirect() {
        val previousPolicy = AggregateUrlPolicy.currentDnsPolicy()
        try {
            AggregateUrlPolicy.installDnsResolver({ delay(2_000L); listOf("223.5.5.5") }, 80L)
            val start = System.currentTimeMillis()
            val result = runBlocking {
                AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns("https://cdn.example.com/a.mp3")
            }
            val elapsed = System.currentTimeMillis() - start
            assertTrue(elapsed < 1_000L, "DNS 超时不得阻塞调用协程超过预算，实际 ${elapsed}ms")
            assertNull(result, "DNS 超时按无结果处理，音频地址校验走 fail-closed")
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previousPolicy)
        }
    }

    @Test
    fun relativeRedirectLocationFollowsRfc3986() {
        assertEquals(
            "https://cdn.example.com/c.mp3",
            AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com/a/b.mp3", "../c.mp3"),
        )
        assertEquals(
            "https://cdn.example.com/dir/other.mp3",
            AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com/dir/a", "other.mp3"),
        )
        assertEquals(
            "https://cdn2.example.com/x",
            AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com/a/b.mp3", "//cdn2.example.com/x"),
        )
        assertEquals(
            "https://cdn.example.com:8443/c.mp3",
            AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com:8443/a/b.mp3", "../c.mp3"),
        )
        assertEquals(
            "https://cdn.example.com/dir/c.mp3",
            AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com/dir/a.mp3", "./c.mp3"),
        )
        assertNull(AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com/a.mp3", "ftp://evil.com/x"))
        assertNull(AggregateUrlPolicy.resolveRedirectLocation("https://cdn.example.com/a.mp3", "https://cdn.example.com/a\\b"))
    }

    @Test
    fun redirectChainRejectsPrivateSecondHopAndHttpsDowngrade() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        try {
            AggregateUrlPolicy.installDnsResolver(
                { host ->
                    if (host == "internal.example.com") listOf("10.0.0.5") else listOf("104.16.1.2")
                },
                1_500L,
            )
            assertNull(
                runBlocking {
                    AggregateUrlPolicy.validateRedirectChainWithDns(
                        "https://m701.music.126.net/song.mp3",
                        listOf("https://internal.example.com/secret.mp3"),
                    )
                },
                "重定向第二跳解析到内网 IP 必须拒绝",
            )
            assertNull(
                AggregateUrlPolicy.validateRedirectChain(
                    "https://m701.music.126.net/song.mp3",
                    listOf("http://m701.music.126.net/plain.mp3"),
                ),
                "HTTPS 降级到 HTTP 必须拒绝",
            )
            assertEquals(
                "https://m801.music.126.net/final.mp3",
                AggregateUrlPolicy.validateRedirectChain(
                    "https://m701.music.126.net/song.mp3",
                    listOf("https://m801.music.126.net/final.mp3"),
                ),
            )
            assertNull(
                AggregateUrlPolicy.validateRedirectChain(
                    "https://m701.music.126.net/song.mp3",
                    List(6) { "https://m801.music.126.net/hop$it.mp3" },
                ),
                "超过 5 跳必须拒绝",
            )
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun redactStripsQueryTokensAndSignatures() {
        val safe = AggregateUrlPolicy.redact("https://m701.music.126.net/song.mp3?token=abc123&sign=xyz")
        assertFalse(safe.contains("abc123"))
        assertFalse(safe.contains("xyz"))
        assertTrue(safe.startsWith("https://m701.music.126.net/song.mp3"))
    }

    // ===== K6.26-C 包 C 必写测试：IPv6 映射/展开写法、DNS 空结果 fail-closed、策略快照 =====

    @Test
    fun `K6_26 IPv6 映射与完整展开写法私网判定无绕过`() {
        val unsafe = listOf(
            "::ffff:7f00:1", // 127.0.0.1 压缩写法
            "0:0:0:0:0:ffff:7f00:1", // 127.0.0.1 完整展开写法（旧实现字符串前缀匹配会漏）
            "::ffff:a00:1", // 10.0.0.1
            "::ffff:0a00:1", // 10.0.0.1 另一种写法
            "::ffff:ac10:1", // 172.16.0.1
            "::ffff:c0a8:1", // 192.168.0.1
            "::ffff:127.0.0.1", // 点分尾部
            "::127.0.0.1", // IPv4-compatible 回环
            "::a00:1", // IPv4-compatible 10.0.0.1
            "2002:7f00:1::", // 6to4 内嵌 127.0.0.1
        )
        unsafe.forEach { ip ->
            assertEquals(true, AggregateUrlPolicy.isUnsafeIpv6(ip), "必须判为危险 IPv6：$ip")
            assertEquals(true, AggregateUrlPolicy.unsafeResolvedAddress(ip), "必须判为危险解析结果：$ip")
        }
        val safe = listOf(
            "::ffff:808:808", // 8.8.8.8 公网映射
            "2606:4700:4700::1111",
            "240e:3b7:3272:d8d0:db8e:8c2e:8e34:1234",
        )
        safe.forEach { ip ->
            assertEquals(false, AggregateUrlPolicy.isUnsafeIpv6(ip), "公网 IPv6 不得误杀：$ip")
        }
        assertEquals(null, AggregateUrlPolicy.isUnsafeIpv6("not-an-ip"))
    }

    @Test
    fun `K6_26 DNS 解析到 IPv4-mapped 私网或返回空列表时按 fail-closed 拒绝`() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        try {
            AggregateUrlPolicy.installDnsResolver({ listOf("::ffff:7f00:1") }, 1_500L)
            assertNotNull(
                runBlocking {
                    AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                },
                "解析到 ::ffff:7f00:1 必须拒绝",
            )
            assertNull(
                runBlocking { AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns("https://cdn.example.com/a.mp3") },
                "解析到 IPv4-mapped 私网的音频地址必须拒绝",
            )
            AggregateUrlPolicy.installDnsResolver({ emptyList() }, 1_500L)
            val emptyReason = runBlocking {
                AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
            }
            assertNotNull(emptyReason, "已安装解析器返回空列表必须 fail-closed 拒绝")
            assertTrue(emptyReason.contains("DNS"), "拒绝原因应明确为 DNS 无解析结果：$emptyReason")
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun `K6_26 DNS 策略快照还原包含安装标记且安装入口原子生效`() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        try {
            AggregateUrlPolicy.restoreDnsPolicy(
                AggregateDnsPolicy(resolver = { emptyList() }, timeoutMs = 1_500L, installed = false),
            )
            assertFalse(AggregateUrlPolicy.dnsResolverInstalled)
            assertEquals(1_500L, AggregateUrlPolicy.dnsTimeoutMs)
            AggregateUrlPolicy.installDnsResolver({ listOf("223.5.5.5") }, 900L)
            assertTrue(AggregateUrlPolicy.dnsResolverInstalled)
            assertEquals(900L, AggregateUrlPolicy.dnsTimeoutMs)
            assertEquals(listOf("223.5.5.5"), runBlocking { AggregateUrlPolicy.dnsResolver("cdn.example.com") })
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }
}
