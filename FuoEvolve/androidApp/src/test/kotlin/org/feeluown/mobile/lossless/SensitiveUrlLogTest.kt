package org.feeluown.mobile.lossless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** K6.17-D2：日志 URL 脱敏不得泄漏 query 中的 token / 密码 / 签名。 */
class SensitiveUrlLogTest {
    @Test
    fun subsonicTokenAndSaltAreRemoved() {
        val redacted = SensitiveUrlLog.redact(
            "http://192.168.1.5:4533/rest/stream?u=alice&t=SECRET_TOKEN&s=abc123&p=pass&v=1.16.1",
        )
        assertEquals("http://192.168.1.5:4533/rest/stream", redacted)
        assertFalse("SECRET_TOKEN" in redacted)
        assertFalse("alice" in redacted)
        assertFalse("pass" in redacted)
    }

    @Test
    fun signedDownloadUrlIsRemoved() {
        val redacted = SensitiveUrlLog.redact(
            "https://archive.org/download/item/track.mp3?X-Amz-Signature=deadbeef&Expires=123",
        )
        assertEquals("https://archive.org/download/item/track.mp3", redacted)
        assertFalse("deadbeef" in redacted)
    }

    @Test
    fun userInfoIsRemoved() {
        val redacted = SensitiveUrlLog.redact("https://user:password@host.example/a/b?k=v")
        assertEquals("https://host.example/a/b", redacted)
        assertFalse("password" in redacted)
    }

    @Test
    fun fragmentAndLongPathAreBounded() {
        val longPath = "/download/" + "x".repeat(200)
        val redacted = SensitiveUrlLog.redact("https://cdn.example.com$longPath#frag")
        assertFalse("frag" in redacted)
        assertEquals(true, redacted.length <= "https://cdn.example.com".length + 121)
    }

    @Test
    fun invalidUrlDoesNotLeakRawText() {
        val redacted = SensitiveUrlLog.redact("not a url with secret=123")
        assertEquals("<invalid-url>", redacted)
        assertFalse("secret" in redacted)
    }
}
