package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.24-C 流预检测试：magic bytes 识别、错误页/短内容拒绝、有界读取与凭据头不泄露。
 *
 * 预检只证明“流地址返回了像音频的字节”，不冒充解码或播放器播放验证。
 */
class StreamPreflightProbeTest {

    private val mp3Head = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0)
    private val mp3FrameHead = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00.toByte())
    private val flacHead = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())
    private val m4aHead = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte())
    private val oggHead = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte())
    private val wavHead = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0, 'W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte())
    private val hlsHead = "#EXTM3U\n#EXT-X-VERSION:3".toByteArray()

    private fun bigAudioBody(head: ByteArray, size: Int = 64 * 1024): ByteArray =
        ByteArray(size) { index -> if (index < head.size) head[index] else 0x55.toByte() }

    private fun probeWith(
        status: HttpStatusCode = HttpStatusCode.OK,
        body: ByteArray,
        contentType: String = "audio/mpeg",
        contentLength: String? = null,
        contentRange: String? = null,
        maxBytes: Int = 8_192,
        seenHeaders: MutableList<String>? = null,
    ): KtorStreamPreflightProbe {
        val engine = MockEngine { request ->
            seenHeaders?.add(request.headers[HttpHeaders.Range].orEmpty())
            val responseHeaders = io.ktor.http.headers {
                append(HttpHeaders.ContentType, contentType)
                if (contentLength != null) append(HttpHeaders.ContentLength, contentLength)
                if (contentRange != null) append(HttpHeaders.ContentRange, contentRange)
            }
            respond(body, status, responseHeaders)
        }
        return KtorStreamPreflightProbe(HttpClient(engine), maxBytes = maxBytes)
    }

    @Test
    fun detectsAllSupportedAudioContainers() {
        assertEquals("mp3", detectAudioContainer(mp3Head))
        assertEquals("mp3", detectAudioContainer(mp3FrameHead))
        assertEquals("flac", detectAudioContainer(flacHead))
        assertEquals("m4a", detectAudioContainer(m4aHead))
        assertEquals("ogg", detectAudioContainer(oggHead))
        assertEquals("wav", detectAudioContainer(wavHead))
        assertEquals("hls", detectAudioContainer(hlsHead))
        assertNull(detectAudioContainer("<html>error</html>".toByteArray()))
        assertNull(detectAudioContainer("{\"code\":403}".toByteArray()))
    }

    @Test
    fun acceptsValidAudioWithMagicBytesAndRangeHeader() {
        val seen = mutableListOf<String>()
        val probe = probeWith(body = bigAudioBody(mp3Head), seenHeaders = seen)
        val result = runBlocking {
            probe.probe(
                "https://cdn.example.com/song.mp3",
                mapOf("Referer" to "https://music.example.com/", "Cookie" to "TOP_SECRET", "Authorization" to "TOKEN"),
            )
        }
        assertTrue(result.ok)
        assertEquals("mp3", result.container)
        assertEquals(HttpStatusCode.OK.value, result.httpStatus)
        assertEquals(8_192, result.bytesRead, "只读前 8KB 即关闭响应流，不下载整曲")
        assertTrue(seen.all { it == "bytes=0-4095" })
    }

    @Test
    fun acceptsPartialContentAndPlainTextWithValidMp3Magic() {
        val partial = runBlocking {
            probeWith(status = HttpStatusCode.PartialContent, body = bigAudioBody(mp3FrameHead))
                .probe("https://cdn.example.com/song.mp3", emptyMap())
        }
        assertTrue(partial.ok)
        assertEquals("mp3", partial.container)

        val plainText = runBlocking {
            probeWith(body = bigAudioBody(flacHead), contentType = "text/plain")
                .probe("https://cdn.example.com/song.flac", emptyMap())
        }
        assertTrue(plainText.ok, "text/plain 但内容是合法音频头时按 magic 放行")
        assertEquals("flac", plainText.container)
    }

    @Test
    fun rejectsHtmlJsonErrorPagesAndShortContent() {
        val html = probeWith(body = bigAudioBody("<html>403 Forbidden</html>".toByteArray()), contentType = "text/html")
        assertFalse(runBlocking { html.probe("https://cdn.example.com/a.mp3", emptyMap()) }.ok)

        val json = probeWith(body = bigAudioBody("{\"code\":403,\"msg\":\"expired\"}".toByteArray()), contentType = "application/json")
        assertFalse(runBlocking { json.probe("https://cdn.example.com/a.mp3", emptyMap()) }.ok)

        val short = probeWith(body = mp3Head, contentType = "audio/mpeg", contentLength = "512")
        assertFalse(runBlocking { short.probe("https://cdn.example.com/a.mp3", emptyMap()) }.ok)

        val forbidden = probeWith(status = HttpStatusCode.Forbidden, body = bigAudioBody(mp3Head))
        assertFalse(runBlocking { forbidden.probe("https://cdn.example.com/a.mp3", emptyMap()) }.ok)

        val notFound = probeWith(status = HttpStatusCode.NotFound, body = bigAudioBody(mp3Head))
        assertFalse(runBlocking { notFound.probe("https://cdn.example.com/a.mp3", emptyMap()) }.ok)
    }

    @Test
    fun rejectsUnsafeUrlAndStripsCredentialHeaders() {
        val unsafe = runBlocking {
            probeWith(body = bigAudioBody(mp3Head))
                .probe("http://127.0.0.1/secret.mp3", emptyMap())
        }
        assertFalse(unsafe.ok, "环回地址必须被 SSRF 策略拒绝")
        assertTrue(unsafe.reason?.contains("SSRF") == true)
    }

    @Test
    fun acceptsPartial206WithSegmentLength4096AndContentRangeTotal() {
        val segment = bigAudioBody(mp3Head, size = 4_096)
        val result = runBlocking {
            probeWith(
                status = HttpStatusCode.PartialContent,
                body = segment,
                contentLength = "4096",
                contentRange = "bytes 0-4095/5234567",
            ).probe("https://m701.music.126.net/song.mp3", emptyMap())
        }
        assertTrue(result.ok, "206 分段响应的 Content-Length 只是本段 4096，总长度须从 Content-Range 取")
        assertEquals("mp3", result.container)
        assertEquals(5_234_567L, result.contentLength)
        assertEquals(4_096, result.bytesRead)

        val tiny = runBlocking {
            probeWith(
                status = HttpStatusCode.PartialContent,
                body = segment,
                contentLength = "4096",
                contentRange = "bytes 0-4095/10000",
            ).probe("https://m701.music.126.net/short.mp3", emptyMap())
        }
        assertFalse(tiny.ok, "206 声明整曲仅 10000 字节须判为短片段")
    }

    @Test
    fun followsSafeHttpsRedirectDuringPreflight() {
        var hops = 0
        val engine = MockEngine { request ->
            hops++
            if (request.url.toString().contains("redirect")) {
                respond(
                    byteArrayOf(),
                    HttpStatusCode.Found,
                    io.ktor.http.headers { append(HttpHeaders.Location, "https://m701.music.126.net/final.mp3") },
                )
            } else {
                respond(
                    bigAudioBody(mp3Head),
                    HttpStatusCode.PartialContent,
                    io.ktor.http.headers {
                        append(HttpHeaders.ContentRange, "bytes 0-4095/4000000")
                        append(HttpHeaders.ContentLength, "4096")
                    },
                )
            }
        }
        val result = runBlocking {
            KtorStreamPreflightProbe(HttpClient(engine))
                .probe("https://cdn.example.com/redirect.mp3", emptyMap())
        }
        assertTrue(result.ok)
        assertEquals(2, hops)
    }

    @Test
    fun schedulerFallsBackWhenPreflightRejectsFirstBackend() {
        val specs = listOf(
            AggregateBackendSpec(
                sourceId = "test", backendId = "bad-html", upstreamKey = "up-bad", priority = 0,
                platform = AggregatePlatform.Netease,
                qualitySupport = setOf("320k"), timeout = 2.seconds,
            ),
            AggregateBackendSpec(
                sourceId = "test", backendId = "good-mp3", upstreamKey = "up-good", priority = 1,
                platform = AggregatePlatform.Netease,
                qualitySupport = setOf("320k"), timeout = 2.seconds,
            ),
        )
        var badCalled = false
        var goodCalled = false
        val probe = object : StreamPreflightProbe {
            override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
                if (url.contains("bad")) StreamPreflightResult(false, reason = "HTML 错误页")
                else StreamPreflightResult(true, container = "mp3", httpStatus = 200)
        }
        val scheduler = AggregateBackendScheduler(
            specs = specs,
            executor = { spec, _, _ ->
                if (spec.backendId == "bad-html") {
                    badCalled = true
                    AggregateBackendOutcome.Success("https://cdn.example.com/bad.mp3", declaredQuality = "320k")
                } else {
                    goodCalled = true
                    AggregateBackendOutcome.Success("https://cdn.example.com/good.mp3", declaredQuality = "320k")
                }
            },
            preflight = probe,
        )
        val result = runBlocking {
            scheduler.resolve(AggregateResolveRequest(sourceId = "test", platform = AggregatePlatform.Netease, songId = "1"))
        }
        assertTrue(badCalled && goodCalled, "首个后端预检失败后须自动尝试下一个后端")
        assertTrue(result is AggregateResolutionResult.Success)
        assertEquals("good-mp3", (result as AggregateResolutionResult.Success).audio.backendId)
    }

    // ===== K6.25-B 包 B 必写预检单测：防 30s 试听、FLAC 魔数、chunked 无长度 =====

    @Test
    fun `K6_25 206 总长过小按期望时长判疑似试听并拒绝`() {
        val segment = bigAudioBody(mp3Head, size = 4_096)
        val result = runBlocking {
            probeWith(
                status = HttpStatusCode.PartialContent,
                body = segment,
                contentLength = "4096",
                contentRange = "bytes 0-4095/450000",
            ).probe("https://m701.music.126.net/preview.mp3", emptyMap(), expectedDurationMs = 240_000L)
        }
        assertFalse(result.ok, "30s 试听长度（450000B / 240s ≈ 15kbps）必须拒绝")
        assertTrue(result.reason?.contains("试听") == true, result.reason)
    }

    @Test
    fun `K6_25 206 完整曲总长通过并透出 Content-Range 总字节与估算码率`() {
        val segment = bigAudioBody(mp3Head, size = 4_096)
        val result = runBlocking {
            probeWith(
                status = HttpStatusCode.PartialContent,
                body = segment,
                contentLength = "4096",
                contentRange = "bytes 0-4095/9600000",
            ).probe("https://m701.music.126.net/full.mp3", emptyMap(), expectedDurationMs = 240_000L)
        }
        assertTrue(result.ok, result.reason)
        assertEquals(9_600_000L, result.contentRangeTotalBytes)
        assertEquals(320, result.estimatedBitrateKbps)
        assertFalse(result.lengthUnverified)
    }

    @Test
    fun `K6_25 200 Content-Length 过小按期望时长判疑似试听并拒绝`() {
        val result = runBlocking {
            probeWith(
                status = HttpStatusCode.OK,
                body = bigAudioBody(mp3Head, size = 8_192),
                contentLength = "500000",
            ).probe("https://m701.music.126.net/preview.mp3", emptyMap(), expectedDurationMs = 240_000L)
        }
        assertFalse(result.ok, "200 仅 500000B / 240s ≈ 16kbps 必须拒绝")
        assertTrue(result.reason?.contains("试听") == true, result.reason)
    }

    @Test
    fun `K6_25 声称 FLAC 但首字节为 ID3 或 MP3 帧头时容器不判无损`() {
        for (head in listOf(mp3Head, mp3FrameHead)) {
            val result = runBlocking {
                probeWith(
                    status = HttpStatusCode.PartialContent,
                    body = bigAudioBody(head, size = 4_096),
                    contentLength = "4096",
                    contentRange = "bytes 0-4095/9600000",
                ).probe("https://m701.music.126.net/fake.flac", emptyMap(), expectedDurationMs = 240_000L)
            }
            assertTrue(result.ok, result.reason)
            assertEquals("mp3", result.container, "假 FLAC 必须按真实 MP3 容器识别")
        }
        val realFlac = runBlocking {
            probeWith(
                status = HttpStatusCode.PartialContent,
                body = bigAudioBody(flacHead, size = 4_096),
                contentLength = "4096",
                contentRange = "bytes 0-4095/30000000",
            ).probe("https://m701.music.126.net/real.flac", emptyMap(), expectedDurationMs = 240_000L)
        }
        assertTrue(realFlac.ok)
        assertEquals("flac", realFlac.container)
    }

    @Test
    fun `K6_25 HTTP 200 chunked 无长度标记 lengthUnverified 而非MetadataVerified`() {
        val result = runBlocking {
            probeWith(
                status = HttpStatusCode.OK,
                body = bigAudioBody(mp3Head),
                contentLength = null,
            ).probe("https://m701.music.126.net/chunked.mp3", emptyMap(), expectedDurationMs = 240_000L)
        }
        assertTrue(result.ok, result.reason)
        assertTrue(result.lengthUnverified, "chunked 无长度须标记未验证完整长度")
        assertEquals("mp3", result.container)
    }

    // ===== K6.26-C 包 C 必写预检测试：64kbps 边界、多跳共享预算、失败分类 =====

    /** K6.26-C：按总字节数与期望时长构造 206 响应，验证 64kbps 试听阈值边界。 */
    private fun probeWithRangeTotal(totalBytes: Long): KtorStreamPreflightProbe = probeWith(
        status = HttpStatusCode.PartialContent,
        body = bigAudioBody(mp3Head, size = 4_096),
        contentLength = "4096",
        contentRange = "bytes 0-4095/$totalBytes",
    )

    @Test
    fun `K6_26 试听码率边界 240s 的 30s320k 与 45s192k 被拦而 128k 完整曲不误杀`() = runBlocking {
        // 240s 歌曲，30s@320k 试听 = 1_200_000 字节 → 估算 40kbps < 64kbps → 拦截。
        val preview320 = probeWithRangeTotal(1_200_000L)
            .probe("https://m701.music.126.net/preview320.mp3", emptyMap(), expectedDurationMs = 240_000L)
        assertFalse(preview320.ok, "240s 的 30s@320k 试听（40kbps）必须被拦下")
        assertEquals(StreamPreflightFailureKind.PreviewBitrate, preview320.failureCategory)
        assertTrue(preview320.reason?.contains("试听") == true, preview320.reason)

        // 240s 歌曲，45s@192k 试听 = 1_080_000 字节 → 估算 36kbps < 64kbps → 拦截。
        val preview192 = probeWithRangeTotal(1_080_000L)
            .probe("https://m701.music.126.net/preview192.mp3", emptyMap(), expectedDurationMs = 240_000L)
        assertFalse(preview192.ok, "240s 的 45s@192k 试听（36kbps）必须被拦下")
        assertEquals(StreamPreflightFailureKind.PreviewBitrate, preview192.failureCategory)
        assertTrue(preview192.reason?.contains("试听") == true, preview192.reason)

        // 240s 完整 128k 曲 = 3_840_000 字节 → 估算 128kbps ≥ 64kbps → 放行。
        val full128 = probeWithRangeTotal(3_840_000L)
            .probe("https://m701.music.126.net/full128.mp3", emptyMap(), expectedDurationMs = 240_000L)
        assertTrue(full128.ok, "正常 128k 完整曲不得被误杀：${full128.reason}")
        assertEquals(128, full128.estimatedBitrateKbps)
        assertNull(full128.failureCategory)

        // 240s 完整 320k 曲 = 9_600_000 字节 → 320kbps → 放行。
        val full320 = probeWithRangeTotal(9_600_000L)
            .probe("https://m701.music.126.net/full320.mp3", emptyMap(), expectedDurationMs = 240_000L)
        assertTrue(full320.ok, full320.reason)
        assertEquals(320, full320.estimatedBitrateKbps)

        // 30s 短歌（期望时长 < 60s）不按码率误杀：480_000 字节 = 128kbps 整曲。
        val shortSong = probeWithRangeTotal(480_000L)
            .probe("https://m701.music.126.net/short.mp3", emptyMap(), expectedDurationMs = 30_000L)
        assertTrue(shortSong.ok, "期望时长 < 60s 的短歌不得按码率误杀：${shortSong.reason}")
    }

    @Test
    fun `K6_26 预检多跳重定向共享同一总预算且跨域不携带凭据头`() = runBlocking {
        val seenAuthHeaders = mutableListOf<Pair<String, String>>()
        var requests = 0
        val engine = MockEngine { request ->
            requests++
            val url = request.url.toString()
            request.headers[HttpHeaders.Cookie]?.let { seenAuthHeaders += "cookie" to it }
            request.headers[HttpHeaders.Authorization]?.let { seenAuthHeaders += "authorization" to it }
            if (url.endsWith("/hop0.mp3") || url.endsWith("/hop1.mp3") || url.endsWith("/hop2.mp3") || url.endsWith("/hop3.mp3")) {
                val nextIndex = url.substringAfterLast("/hop").substringBefore(".mp3").toInt() + 1
                kotlinx.coroutines.delay(250L)
                respond(
                    byteArrayOf(),
                    HttpStatusCode.Found,
                    io.ktor.http.headers {
                        append(HttpHeaders.Location, "https://cdn$nextIndex.example.com/hop$nextIndex.mp3")
                    },
                )
            } else {
                respond(
                    bigAudioBody(mp3Head, size = 4_096),
                    HttpStatusCode.PartialContent,
                    io.ktor.http.headers {
                        append(HttpHeaders.ContentRange, "bytes 0-4095/9600000")
                        append(HttpHeaders.ContentLength, "4096")
                    },
                )
            }
        }
        // 总超时 400ms；每跳延迟 250ms、共 4 跳（若每跳重置满额超时总耗时会 >1000ms）。
        val probe = KtorStreamPreflightProbe(HttpClient(engine), timeoutMillis = 400L)
        val started = System.nanoTime()
        val result = probe.probe(
            "https://cdn.example.com/hop0.mp3",
            mapOf("Cookie" to "MUSIC_U=TOP_SECRET", "Authorization" to "Bearer TOP_SECRET", "Referer" to "https://music.example.com/"),
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertFalse(result.ok, "多跳总耗时超出 400ms 总预算必须超时")
        assertEquals(StreamPreflightFailureKind.Timeout, result.failureCategory)
        assertTrue(elapsedMs < 900L, "多跳必须共享同一总预算，实际耗时 ${elapsedMs}ms（每跳重置将 >1000ms）")
        assertTrue(requests <= 3, "预算耗尽后不得继续重定向，实际请求数 $requests")
        assertTrue(seenAuthHeaders.isEmpty(), "预检请求绝不得携带 Cookie/Authorization：$seenAuthHeaders")
    }

    @Test
    fun `K6_26 预检失败分类覆盖HTTP状态非法magic与超时`() = runBlocking {
        val forbidden = probeWith(status = HttpStatusCode.Forbidden, body = bigAudioBody(mp3Head))
            .probe("https://cdn.example.com/a.mp3", emptyMap())
        assertFalse(forbidden.ok)
        assertEquals(StreamPreflightFailureKind.HttpStatus, forbidden.failureCategory)

        val html = probeWith(body = bigAudioBody("<html>403</html>".toByteArray()), contentType = "text/html")
            .probe("https://cdn.example.com/a.mp3", emptyMap())
        assertFalse(html.ok)
        assertEquals(StreamPreflightFailureKind.InvalidMagic, html.failureCategory)

        // 预检自身延迟 500ms，但调用方剩余预算只有 100ms → 按调用方预算超时并归类 Timeout。
        val slowEngine = MockEngine {
            kotlinx.coroutines.delay(500L)
            respond(
                bigAudioBody(mp3Head),
                HttpStatusCode.PartialContent,
                io.ktor.http.headers {
                    append(HttpHeaders.ContentRange, "bytes 0-4095/9600000")
                    append(HttpHeaders.ContentLength, "4096")
                },
            )
        }
        val timed = KtorStreamPreflightProbe(HttpClient(slowEngine), timeoutMillis = 2_500L)
            .probe("https://cdn.example.com/slow.mp3", emptyMap(), expectedDurationMs = 240_000L, timeoutMs = 100L)
        assertFalse(timed.ok)
        assertEquals(StreamPreflightFailureKind.Timeout, timed.failureCategory)
    }
}
