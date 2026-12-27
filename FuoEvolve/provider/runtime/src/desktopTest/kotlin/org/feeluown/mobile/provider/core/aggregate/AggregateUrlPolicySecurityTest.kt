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
        val previous = AggregateUrlPolicy.dnsResolver
        val unsafeIps = listOf(
            "127.0.0.1", "10.0.0.5", "192.168.1.2", "169.254.169.254", "0.0.0.0",
            "100.64.0.1", "172.16.0.1", "224.0.0.1",
        )
        try {
            unsafeIps.forEach { ip ->
                AggregateUrlPolicy.dnsResolver = { host -> if (host == "cdn.example.com") listOf(ip) else emptyList() }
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
            AggregateUrlPolicy.dnsResolver = { listOf("104.16.1.2") }
            assertNull(
                runBlocking {
                    AggregateUrlPolicy.apiRejectionReasonWithDns("https://cdn.example.com/api", setOf("cdn.example.com"))
                },
            )
        } finally {
            AggregateUrlPolicy.dnsResolver = previous
        }
    }

    @Test
    fun rejectsDomainResolvingToUnsafeIpv6OrMixedRecords() {
        val previous = AggregateUrlPolicy.dnsResolver
        val unsafe = listOf(
            "::1", "::", "fc00::1", "fd12::1", "fe80::1", "ff02::1", "::ffff:127.0.0.1", "::ffff:10.0.0.5",
        )
        try {
            unsafe.forEach { ip ->
                AggregateUrlPolicy.dnsResolver = { listOf(ip) }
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
                AggregateUrlPolicy.dnsResolver = { listOf(public) }
                assertNull(
                    runBlocking {
                        AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                    },
                    "公网地址 $public 应放行",
                )
            }
            // 公网 + 私网混合记录按 fail-closed 拒绝
            AggregateUrlPolicy.dnsResolver = { listOf("223.5.5.5", "fd12::1") }
            assertNotNull(
                runBlocking {
                    AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
                },
                "混合记录含私网地址必须拒绝",
            )
        } finally {
            AggregateUrlPolicy.dnsResolver = previous
        }
    }

    @Test
    fun dnsTimeoutDoesNotBlockAndFailsClosedForAudioRedirect() {
        val previousResolver = AggregateUrlPolicy.dnsResolver
        val previousTimeout = AggregateUrlPolicy.dnsTimeoutMs
        try {
            AggregateUrlPolicy.dnsTimeoutMs = 80L
            AggregateUrlPolicy.dnsResolver = { delay(2_000L); listOf("223.5.5.5") }
            val start = System.currentTimeMillis()
            val result = runBlocking {
                AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns("https://cdn.example.com/a.mp3")
            }
            val elapsed = System.currentTimeMillis() - start
            assertTrue(elapsed < 1_000L, "DNS 超时不得阻塞调用协程超过预算，实际 ${elapsed}ms")
            assertNull(result, "DNS 超时按无结果处理，音频地址校验走 fail-closed")
        } finally {
            AggregateUrlPolicy.dnsResolver = previousResolver
            AggregateUrlPolicy.dnsTimeoutMs = previousTimeout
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
        val previous = AggregateUrlPolicy.dnsResolver
        try {
            AggregateUrlPolicy.dnsResolver = { host ->
                if (host == "internal.example.com") listOf("10.0.0.5") else listOf("104.16.1.2")
            }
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
            AggregateUrlPolicy.dnsResolver = previous
        }
    }

    @Test
    fun redactStripsQueryTokensAndSignatures() {
        val safe = AggregateUrlPolicy.redact("https://m701.music.126.net/song.mp3?token=abc123&sign=xyz")
        assertFalse(safe.contains("abc123"))
        assertFalse(safe.contains("xyz"))
        assertTrue(safe.startsWith("https://m701.music.126.net/song.mp3"))
    }
}
