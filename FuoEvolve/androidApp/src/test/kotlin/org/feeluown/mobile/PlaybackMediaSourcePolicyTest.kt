package org.feeluown.mobile

import androidx.media3.common.PlaybackException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.24-G Android 播放媒体源与错误分类测试（纯 JVM 确定性）。
 */
class PlaybackMediaSourcePolicyTest {

    @Test
    fun hlsUrlDetectionIgnoresQueryString() {
        assertTrue(isHlsPlaybackUrl("https://cdn.example.com/live/index.m3u8?token=secret"))
        assertTrue(isHlsPlaybackUrl("https://cdn.example.com/LIVE/INDEX.M3U8#frag"))
        assertFalse(isHlsPlaybackUrl("https://cdn.example.com/song.mp3?name=index.m3u8"))
    }

    @Test
    fun cdnHeadersStripCredentialsAndKeepReferer() {
        val safe = sanitizeCdnHeadersForPlayer(
            mapOf(
                "Cookie" to "session=secret",
                "Authorization" to "Bearer secret",
                "Referer" to "https://music.163.com/",
                "User-Agent" to "Mozilla/5.0",
            ),
        )
        assertEquals(
            mapOf(
                "Referer" to "https://music.163.com/",
                "User-Agent" to "Mozilla/5.0",
            ),
            safe,
        )
        assertFalse(safe.keys.any { it.equals("cookie", ignoreCase = true) || it.equals("authorization", ignoreCase = true) })
    }

    @Test
    fun mediaCacheKeyIsStableAcrossSignaturesAndLineAttempts() {
        val urlA = "https://cdn.example.com/song.mp3?sign=secret&exp=100"
        val urlB = "https://cdn.example.com/song.mp3?sign=other&exp=200"
        val keyA = mediaCacheKey("stellarwave-aggregate:wy:347230", "bileizhen-wy", urlA)
        val keyB = mediaCacheKey("stellarwave-aggregate:wy:347230", "bileizhen-wy", urlB)
        assertEquals(keyA, keyB, "同曲同后端不同签名 query 必须命中同一缓存分片")
        assertFalse(keyA.contains("sign="), "缓存键不得包含会过期的签名 query")
        assertFalse(keyA.contains("line="), "缓存键不得包含自增 lineAttemptKey")
        val otherBackend = mediaCacheKey("stellarwave-aggregate:wy:347230", "xinghai-wy", urlA)
        assertTrue(keyA != otherBackend, "不同后端必须隔离缓存槽")
        val otherTrack = mediaCacheKey("stellarwave-aggregate:wy:347231", "bileizhen-wy", urlA)
        assertTrue(keyA != otherTrack, "不同曲目必须隔离缓存槽")
    }

    @Test
    fun classifiesHttpForbiddenTimeoutParsingAndDecoderErrors() {
        assertEquals(
            PlaybackErrorKind.ADDRESS_EXPIRED,
            classifyPlaybackFailureKind(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403, listOf("InvalidResponseCodeException")),
        )
        assertEquals(
            PlaybackErrorKind.HTTP_ERROR,
            classifyPlaybackFailureKind(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 500, emptyList()),
        )
        assertEquals(
            PlaybackErrorKind.TIMEOUT,
            classifyPlaybackFailureKind(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, null, listOf("SocketTimeoutException")),
        )
        assertEquals(
            PlaybackErrorKind.NETWORK,
            classifyPlaybackFailureKind(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, null, listOf("UnknownHostException")),
        )
        assertEquals(
            PlaybackErrorKind.PARSING,
            classifyPlaybackFailureKind(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                null,
                emptyList(),
                "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
            ),
        )
        assertEquals(
            PlaybackErrorKind.DECODE,
            classifyPlaybackFailureKind(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, null, emptyList(), "ERROR_CODE_DECODER_INIT_FAILED"),
        )
        assertEquals(
            PlaybackErrorKind.UNKNOWN,
            classifyPlaybackFailureKind(PlaybackException.ERROR_CODE_UNSPECIFIED, null, emptyList(), "ERROR_CODE_UNSPECIFIED"),
        )
    }
}
