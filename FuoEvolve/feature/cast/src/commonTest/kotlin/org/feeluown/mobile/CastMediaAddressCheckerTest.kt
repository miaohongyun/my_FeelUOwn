package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastMediaAddressCheckerTest {
    @Test
    fun httpsAudioAddressIsAllowed() {
        val result = CastMediaAddressChecker.check(
            url = "https://cdn.example.com/music/song.mp3",
            mimeType = "audio/mpeg",
        )
        assertTrue(result.allowed)
        assertNull(result.code)
        assertFalse(result.requiresTemporaryCredential)
    }

    @Test
    fun lanHttpRequiresExplicitAllowOrLocalProxyStream() {
        val url = "http://192.168.1.100:8080/stream.mp3"
        assertEquals(
            CastAddressRejectCode.CLEARTEXT_HTTP_NOT_ALLOWED,
            CastMediaAddressChecker.check(url).code,
        )
        assertTrue(CastMediaAddressChecker.check(url, allowLanHttp = true).allowed)
        val proxyResult = CastMediaAddressChecker.check(url, isLocalProxyStream = true)
        assertTrue(proxyResult.allowed)
    }

    @Test
    fun fileContentUserInfoAndBadUrlsAreRejected() {
        assertEquals(
            CastAddressRejectCode.FILE_SCHEME_NOT_ALLOWED,
            CastMediaAddressChecker.check("file:///storage/emulated/0/a.mp3").code,
        )
        assertEquals(
            CastAddressRejectCode.CONTENT_SCHEME_NOT_ALLOWED,
            CastMediaAddressChecker.check("content://media/external/audio/media/1").code,
        )
        assertEquals(
            CastAddressRejectCode.USERINFO_NOT_ALLOWED,
            CastMediaAddressChecker.check("https://user:pass@example.com/a.mp3").code,
        )
        assertEquals(CastAddressRejectCode.INVALID_URL, CastMediaAddressChecker.check("not a url").code)
        assertEquals(CastAddressRejectCode.UNSUPPORTED_SCHEME, CastMediaAddressChecker.check("ftp://example.com/a.mp3").code)
    }

    @Test
    fun loopbackAddressesAreRejectedWithTvUnreachableCode() {
        listOf(
            "http://127.0.0.1:8080/a.mp3",
            "http://127.8.9.10/a.mp3",
            "https://localhost/a.mp3",
            "http://LOCALHOST:8080/a.mp3",
            "http://[::1]:8080/a.mp3",
            "https://::1/a.mp3",
        ).forEach { url ->
            val result = CastMediaAddressChecker.check(url, allowLanHttp = true, isLocalProxyStream = true)
            assertFalse(result.allowed, url)
            assertEquals(CastAddressRejectCode.LOOPBACK_NOT_REACHABLE_BY_TV, result.code, url)
            assertTrue(result.message.contains("局域网 HTTP 代理流"))
            assertFalse(result.message.contains(url))
        }
    }

    @Test
    fun lanHostParsingUsesPureStrings() {
        assertTrue(CastMediaAddressChecker.isLanOrPrivateHost("192.168.1.5"))
        assertTrue(CastMediaAddressChecker.isLanOrPrivateHost("10.0.0.2"))
        assertTrue(CastMediaAddressChecker.isLanOrPrivateHost("172.16.3.4"))
        assertFalse(CastMediaAddressChecker.isLanOrPrivateHost("8.8.8.8"))
        assertTrue(CastMediaAddressChecker.isLoopbackHost("127.255.255.254"))
        assertFalse(CastMediaAddressChecker.isLoopbackHost("128.0.0.1"))
    }

    @Test
    fun nonAudioMimeTypesAreRejected() {
        assertEquals(
            CastAddressRejectCode.MIME_NOT_AUDIO_MEDIA,
            CastMediaAddressChecker.check("https://example.com/page", mimeType = "text/html").code,
        )
        assertEquals(
            CastAddressRejectCode.MIME_NOT_AUDIO_MEDIA,
            CastMediaAddressChecker.check("https://example.com/api", mimeType = "application/json").code,
        )
        assertTrue(CastMediaAddressChecker.check("https://example.com/a.flac", mimeType = "audio/flac; charset=binary").allowed)
    }

    @Test
    fun protocolInfoMatchingAllowsMatchRejectsMismatchAndPassesUnknown() {
        val mp3Only = "http-get:*:audio/mpeg:*"
        val match = CastMediaAddressChecker.check(
            url = "https://cdn.example.com/a.mp3",
            mimeType = "audio/mpeg",
            sinkProtocolInfo = mp3Only,
        )
        assertTrue(match.allowed)
        assertTrue(match.formatVerified)

        val mismatch = CastMediaAddressChecker.check(
            url = "https://cdn.example.com/a.flac",
            mimeType = "audio/flac",
            sinkProtocolInfo = mp3Only,
        )
        assertFalse(mismatch.allowed)
        assertEquals(CastAddressRejectCode.DEVICE_FORMAT_MAY_NOT_SUPPORT, mismatch.code)
        assertTrue(mismatch.message.contains("设备可能不支持该格式"))

        val unknown = CastMediaAddressChecker.check(
            url = "https://cdn.example.com/a.flac",
            mimeType = "audio/flac",
            sinkProtocolInfo = null,
        )
        assertTrue(unknown.allowed)
        assertFalse(unknown.formatVerified)

        val audioWildcard = CastMediaAddressChecker.check(
            url = "https://cdn.example.com/a.ogg",
            mimeType = "audio/ogg",
            sinkProtocolInfo = "http-get:*:audio/*:*",
        )
        assertTrue(audioWildcard.allowed)
        assertTrue(audioWildcard.formatVerified)
    }

    @Test
    fun temporaryCredentialsAreFlaggedWithoutLeakingQueryValues() {
        val result = CastMediaAddressChecker.check(
            url = "https://cdn.example.com/a.mp3?vkey=SUPER_SECRET_VKEY&other=1",
            mimeType = "audio/mpeg",
        )
        assertTrue(result.allowed)
        assertTrue(result.requiresTemporaryCredential)
        assertFalse(result.message.contains("SUPER_SECRET_VKEY"))
        assertFalse(result.message.contains("?"))
    }
}
