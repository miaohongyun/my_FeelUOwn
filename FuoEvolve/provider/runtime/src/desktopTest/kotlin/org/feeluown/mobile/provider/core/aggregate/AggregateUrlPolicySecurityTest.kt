package org.feeluown.mobile.provider.core.aggregate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.24-G 网络安全测试：DNS 解析后私网 IP 拦截、受控重定向链与日志脱敏。
 */
class AggregateUrlPolicySecurityTest {

    @Test
    fun rejectsDomainResolvingToPrivateOrLinkLocalIpv4() {
        val previous = AggregateUrlPolicy.dnsResolver
        val unsafeIps = listOf("127.0.0.1", "10.0.0.5", "192.168.1.2", "169.254.169.254", "0.0.0.0")
        try {
            unsafeIps.forEach { ip ->
                AggregateUrlPolicy.dnsResolver = { host -> if (host == "cdn.example.com") listOf(ip) else emptyList() }
                assertNotNull(
                    AggregateUrlPolicy.apiRejectionReason("https://cdn.example.com/api", setOf("cdn.example.com")),
                    "解析到 $ip 的域名必须被拒绝",
                )
                assertNull(
                    AggregateUrlPolicy.validateOrUpgradeAudioUrl("https://cdn.example.com/song.mp3"),
                    "解析到 $ip 的音频地址必须被拒绝",
                )
            }
            AggregateUrlPolicy.dnsResolver = { listOf("104.16.1.2") }
            assertNull(AggregateUrlPolicy.apiRejectionReason("https://cdn.example.com/api", setOf("cdn.example.com")))
        } finally {
            AggregateUrlPolicy.dnsResolver = previous
        }
    }

    @Test
    fun redirectChainRejectsPrivateSecondHopAndHttpsDowngrade() {
        val previous = AggregateUrlPolicy.dnsResolver
        try {
            AggregateUrlPolicy.dnsResolver = { host ->
                if (host == "internal.example.com") listOf("10.0.0.5") else listOf("104.16.1.2")
            }
            assertNull(
                AggregateUrlPolicy.validateRedirectChain(
                    "https://m701.music.126.net/song.mp3",
                    listOf("https://internal.example.com/secret.mp3"),
                ),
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
