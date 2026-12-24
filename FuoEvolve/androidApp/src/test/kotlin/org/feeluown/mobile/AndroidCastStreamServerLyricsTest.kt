package org.feeluown.mobile

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.23 电视歌词 HTTP 宿主路由的真实请求测试（真实 ServerSocket + 原始 HTTP 报文）。 */
class AndroidCastStreamServerLyricsTest {
    private data class HttpResult(
        val status: Int,
        val headers: Map<String, String>,
        val body: String,
    )

    private class TestServer(
        ttlMs: Long = 600_000L,
        private val upstreamUrl: String = "http://127.0.0.1:1/never.mp3",
    ) : Closeable {
        var nowMs: Long = 1_000L
        val castServer = AndroidCastStreamServer(
            lyricsRandom = CountingRandomSource(),
            lyricsClock = { nowMs },
            lyricsTtlMs = ttlMs,
        )
        var streamUrl: String = ""
            private set
        var authUrl: String = ""
            private set
        var port: Int = 0
            private set

        suspend fun start() {
            streamUrl = castServer.publish(
                CastStreamSource(url = upstreamUrl, title = "晴天", artist = "周杰伦"),
            )
            authUrl = castServer.lyricsAuthorizationUrl()
            port = URL(authUrl).port
        }

        fun authPath(): String = URL(authUrl).path

        fun sessionId(): String = authPath().split('/').filter { it.isNotEmpty() }[1]

        fun authorizationToken(): String = authPath().split('/').filter { it.isNotEmpty() }.last()

        fun streamPath(): String = URL(streamUrl).path

        override fun close() {
            castServer.close()
        }
    }

    private class CountingRandomSource : TvLyricsRandomSource {
        private var counter = 0

        override fun nextBytes(bytes: ByteArray) {
            for (index in bytes.indices) {
                counter = (counter + 1) % 251 + 1
                bytes[index] = counter.toByte()
            }
        }
    }

    private class FakeUpstream : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int = socket.localPort
        val connections = AtomicInteger(0)

        init {
            Thread({
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (error: Exception) {
                        break
                    }
                    connections.incrementAndGet()
                    client.use { connection ->
                        val reader = connection.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        connection.getOutputStream().apply {
                            write(
                                "HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: 4\r\nConnection: close\r\n\r\nabcd"
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            flush()
                        }
                    }
                }
            }, "fake-upstream").apply {
                isDaemon = true
                start()
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    @Test
    fun authorizationPathIsConsumedOnceAndOnlyDeliversThePlayerPage() = runTest {
        TestServer().use { server ->
            server.start()
            val first = authorize(server)
            assertEquals(200, first.status)
            assertTrue(first.body.contains("<title>电视歌词</title>"))
            assertTrue(first.body.contains("X-Lyrics-Key"))
            val receiverKey = receiverKeyFrom(first.body)
            assertTrue(receiverKey.matches(Regex("[0-9a-f]+")))
            assertFalse(first.body.contains(server.authorizationToken()))
            assertFalse(first.body.contains("http://"))
            assertFalse(first.headers.containsKey("set-cookie"))
            assertFalse(first.body.contains("Cookie", ignoreCase = true))

            val replay = authorize(server)
            assertEquals(410, replay.status)
            assertFalse(replay.body.contains(server.authorizationToken()))
        }
    }

    @Test
    fun unauthorizedRequestsCannotReadPageSnapshotOrAssets() = runTest {
        TestServer().use { server ->
            server.start()
            val sessionId = server.sessionId()
            assertEquals(401, request(server.port, "GET", "/lyrics/$sessionId").status)
            assertEquals(401, request(server.port, "GET", "/lyrics/$sessionId/snapshot").status)
            assertEquals(401, request(server.port, "GET", "/lyrics/$sessionId/app.js").status)
            assertEquals(401, request(server.port, "GET", "/lyrics/$sessionId/style.css").status)

            authorize(server)
            val wrongKey = mapOf("X-Lyrics-Key" to "deadbeef")
            assertEquals(401, request(server.port, "GET", "/lyrics/$sessionId/snapshot", wrongKey).status)
            assertEquals(401, request(server.port, "GET", "/lyrics/$sessionId", wrongKey).status)
        }
    }

    @Test
    fun authorizedReceiverReadsPageSnapshotScriptAndStyleWithoutCredentialLeaks() = runTest {
        TestServer().use { server ->
            server.start()
            val auth = authorize(server)
            val receiverKey = receiverKeyFrom(auth.body)
            val sessionId = server.sessionId()
            val authToken = server.authorizationToken()
            val headers = mapOf("X-Lyrics-Key" to receiverKey)

            val emptySnapshot = request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers)
            assertEquals(200, emptySnapshot.status)
            assertEquals("{}", emptySnapshot.body)

            assertNull(
                server.castServer.publishLyricsSnapshot(
                    TvLyricsSnapshot(
                        track = TvLyricsTrackIdentity(
                            trackId = "track-1",
                            title = "晴天",
                            artists = "周杰伦",
                            album = "叶惠美",
                        ),
                        positionMs = 12_000L,
                        durationMs = 269_000L,
                        currentLine = TvLyricsLine(text = "故事的小黄花", translation = "Story's little yellow flower"),
                        nextLine = TvLyricsLine(text = "从出生那年就飘着"),
                        emittedAtMs = 1_000L,
                    ),
                ),
            )

            val snapshot = request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers)
            assertEquals(200, snapshot.status)
            assertTrue(snapshot.body.contains("\"title\":\"晴天\""))
            assertTrue(snapshot.body.contains("\"hasWordTiming\":false"))
            assertTrue(snapshot.body.contains("\"currentWords\":[]"))
            assertFalse(snapshot.body.contains("http://"))
            assertFalse(snapshot.body.contains("Cookie", ignoreCase = true))
            assertFalse(snapshot.body.contains(authToken))
            assertFalse(snapshot.body.contains(receiverKey))
            assertFalse(snapshot.headers.containsKey("set-cookie"))

            val page = request(server.port, "GET", "/lyrics/$sessionId", headers)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("<title>电视歌词</title>"))
            assertFalse(page.body.contains(authToken))
            assertFalse(page.body.contains(receiverKey))
            assertFalse(page.body.contains("http://"))
            assertFalse(page.body.contains("Cookie", ignoreCase = true))

            val script = request(server.port, "GET", "/lyrics/$sessionId/app.js", headers)
            assertEquals(200, script.status)
            assertTrue(script.body.contains("positionMs + (now - snapshot.emittedAtMs)"))
            assertFalse(script.body.contains(authToken))
            assertFalse(script.body.contains(receiverKey))
            assertFalse(script.body.contains("http://"))

            val style = request(server.port, "GET", "/lyrics/$sessionId/style.css", headers)
            assertEquals(200, style.status)
            assertTrue(style.body.contains("#current"))
            assertFalse(style.body.contains(authToken))
            assertFalse(style.body.contains(receiverKey))
            assertFalse(style.body.contains("http://"))

            server.castServer.publishLyricsSnapshot(
                TvLyricsSnapshot(
                    track = TvLyricsTrackIdentity(trackId = "track-2", title = "稻香", artists = "周杰伦"),
                    positionMs = 5_000L,
                    durationMs = 223_000L,
                    currentLine = TvLyricsLine(
                        text = "对这个世界如果你有太多的抱怨",
                        words = listOf(
                            TvLyricsWord("对", 5_000L, 5_200L),
                            TvLyricsWord("这个", 5_200L, 5_500L),
                        ),
                    ),
                    emittedAtMs = 2_000L,
                ),
            )
            val worded = request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers)
            assertEquals(200, worded.status)
            assertTrue(worded.body.contains("\"hasWordTiming\":true"))
            assertTrue(worded.body.contains("\"currentWords\":[{\"text\":\"对\""))
        }
    }

    @Test
    fun expiredAndInvalidatedSessionsAreRejected() = runTest {
        TestServer(ttlMs = 20_000L).use { server ->
            server.start()
            val auth = authorize(server)
            val receiverKey = receiverKeyFrom(auth.body)
            val sessionId = server.sessionId()
            val headers = mapOf("X-Lyrics-Key" to receiverKey)
            assertEquals(200, request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers).status)

            server.nowMs += 20_000L
            assertEquals(410, request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers).status)
            val pageAfterExpiry = request(server.port, "GET", "/lyrics/$sessionId", headers).status
            assertTrue(pageAfterExpiry == 404 || pageAfterExpiry == 410)
        }

        TestServer().use { server ->
            server.start()
            val auth = authorize(server)
            val receiverKey = receiverKeyFrom(auth.body)
            val sessionId = server.sessionId()
            val headers = mapOf("X-Lyrics-Key" to receiverKey)
            assertEquals(200, request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers).status)

            server.castServer.invalidateLyricsSession()
            assertEquals(404, request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers).status)
            assertEquals(404, request(server.port, "GET", "/lyrics/$sessionId", headers).status)
            assertEquals(404, authorize(server).status)
        }
    }

    @Test
    fun nonGetRequestsAreRejectedOnLyricsRoutes() = runTest {
        TestServer().use { server ->
            server.start()
            val auth = authorize(server)
            val receiverKey = receiverKeyFrom(auth.body)
            val sessionId = server.sessionId()
            val headers = mapOf("X-Lyrics-Key" to receiverKey)
            assertEquals(405, request(server.port, "POST", "/lyrics/$sessionId/snapshot", headers).status)
            assertEquals(405, request(server.port, "HEAD", "/lyrics/$sessionId/snapshot", headers).status)
            assertEquals(405, request(server.port, "PUT", "/lyrics/$sessionId", headers).status)
            assertEquals(405, request(server.port, "DELETE", "/lyrics/$sessionId/app.js", headers).status)
            assertEquals(405, request(server.port, "POST", server.authPath()).status)
        }
    }

    @Test
    fun traversalProxyAndQueryRequestsAreRejected() = runTest {
        TestServer().use { server ->
            server.start()
            // 查询参数携带 url= 时也绝不能消费一次性授权
            val authWithQuery = request(server.port, "GET", "${server.authPath()}?url=http://cdn.example/song.mp3")
            assertEquals(400, authWithQuery.status)
            val auth = authorize(server)
            assertEquals(200, auth.status)
            val receiverKey = receiverKeyFrom(auth.body)
            val sessionId = server.sessionId()
            val headers = mapOf("X-Lyrics-Key" to receiverKey)

            val rejected = listOf(
                "/lyrics/$sessionId/../snapshot",
                "/lyrics/$sessionId/%2e%2e/snapshot",
                "/lyrics/$sessionId/%2E%2E/proxy",
                "/lyrics/$sessionId/..%2f..%2fetc/passwd",
                "/lyrics/$sessionId/proxy",
                "/lyrics/$sessionId/fetch",
                "/lyrics/$sessionId/snapshot?url=http://cdn.example/song.mp3",
                "/lyrics/$sessionId/snapshot?url=",
                "/lyrics/$sessionId/snapshot?x=1",
                "/lyrics/$sessionId/app.js?url=http://cdn.example/a.js",
                "/proxy",
            )
            for (path in rejected) {
                val result = request(server.port, "GET", path, headers)
                assertTrue(
                    result.status in setOf(400, 403, 404),
                    "expected rejection for $path but got ${result.status}",
                )
                assertFalse(result.body.contains("http://"), "response for $path leaked a media url")
            }
        }
    }

    @Test
    fun lyricsRoutesNeverTouchUpstreamWhileStreamRouteAndStopRevocationStillWork() = runTest {
        val upstream = FakeUpstream()
        try {
            TestServer(upstreamUrl = "http://127.0.0.1:${upstream.port}/song.mp3").use { server ->
                server.start()
                val auth = authorize(server)
                val receiverKey = receiverKeyFrom(auth.body)
                val sessionId = server.sessionId()
                val headers = mapOf("X-Lyrics-Key" to receiverKey)

                request(server.port, "GET", "/lyrics/$sessionId", headers)
                request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers)
                request(server.port, "GET", "/lyrics/$sessionId/app.js", headers)
                request(server.port, "GET", "/lyrics/$sessionId/style.css", headers)
                request(server.port, "GET", "/lyrics/$sessionId/proxy", headers)
                request(
                    server.port,
                    "GET",
                    "/lyrics/$sessionId/snapshot?url=http://127.0.0.1:${upstream.port}/song.mp3",
                    headers,
                )
                request(server.port, "GET", "/lyrics/$sessionId/../stream", headers)
                assertEquals(0, upstream.connections.get(), "lyrics routes must never fetch the upstream audio")

                val streamResponse = request(server.port, "GET", server.streamPath())
                assertEquals(200, streamResponse.status)
                assertEquals("abcd", streamResponse.body)
                assertEquals(1, upstream.connections.get())

                val streamSid = URL(server.streamUrl).path.split('/').filter { it.isNotEmpty() }[3]
                assertEquals(
                    403,
                    request(server.port, "GET", "/stream/wrong/$streamSid/audio.mp3").status,
                )

                server.castServer.release(server.streamUrl)
                assertEquals(404, request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers).status)
                assertEquals(404, request(server.port, "GET", "/lyrics/$sessionId", headers).status)
                assertEquals(404, request(server.port, "GET", "/lyrics/$sessionId/app.js", headers).status)
            }
        } finally {
            upstream.close()
        }
    }

    @Test
    fun responsesAndLogsContainNoMediaUrlCookieOrCredential() = runTest {
        val logs = mutableListOf<String>()
        AppLogger.install(AppLogSink { _, tag, message, throwableText ->
            logs += listOfNotNull(tag, message, throwableText).joinToString(" | ")
        })
        try {
            val upstream = FakeUpstream()
            try {
                TestServer(upstreamUrl = "http://127.0.0.1:${upstream.port}/song.mp3").use { server ->
                    server.start()
                    val auth = authorize(server)
                    val receiverKey = receiverKeyFrom(auth.body)
                    val sessionId = server.sessionId()
                    val headers = mapOf("X-Lyrics-Key" to receiverKey)
                    val authToken = server.authorizationToken()
                    val upstreamUrl = "http://127.0.0.1:${upstream.port}/song.mp3"

                    val responses = listOf(
                        "authorize" to auth,
                        "page" to request(server.port, "GET", "/lyrics/$sessionId", headers),
                        "snapshot" to request(server.port, "GET", "/lyrics/$sessionId/snapshot", headers),
                        "script" to request(server.port, "GET", "/lyrics/$sessionId/app.js", headers),
                        "style" to request(server.port, "GET", "/lyrics/$sessionId/style.css", headers),
                        "unauthorized" to request(server.port, "GET", "/lyrics/$sessionId/snapshot"),
                        "proxy" to request(server.port, "GET", "/lyrics/$sessionId/proxy", headers),
                        "query" to request(server.port, "GET", "/lyrics/$sessionId/snapshot?url=$upstreamUrl", headers),
                        "method" to request(server.port, "POST", "/lyrics/$sessionId/snapshot", headers),
                    )
                    for ((name, response) in responses) {
                        assertFalse(response.headers.containsKey("set-cookie"), "$name must not set cookies")
                        assertFalse(response.body.contains(upstreamUrl), "$name must not leak the media url")
                        assertFalse(response.body.contains("http://"), "$name must not contain any http url")
                        assertFalse(
                            response.body.contains("Cookie", ignoreCase = true),
                            "$name must not mention cookies",
                        )
                        assertFalse(
                            response.body.contains(authToken),
                            "$name must not echo the authorization token",
                        )
                        if (name != "authorize") {
                            assertFalse(
                                response.body.contains(receiverKey),
                                "$name must not contain the receiver key",
                            )
                        }
                    }

                    val joinedLogs = logs.joinToString("\n")
                    assertFalse(joinedLogs.contains(authToken), "logs must not contain the authorization token")
                    assertFalse(joinedLogs.contains(receiverKey), "logs must not contain the receiver key")
                    assertFalse(joinedLogs.contains(upstreamUrl), "logs must not contain the media url")
                    assertFalse(joinedLogs.contains("http://"), "logs must not contain any media url")
                    assertFalse(joinedLogs.contains("Cookie", ignoreCase = true), "logs must not mention cookies")
                }
            } finally {
                upstream.close()
            }
        } finally {
            AppLogger.install(AppLogSink { _, _, _, _ -> })
        }
    }

    private fun request(
        port: Int,
        method: String,
        target: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val text = buildString {
                append("$method $target HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(text.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val separator = raw.indexOf("\r\n\r\n")
            val head = if (separator >= 0) raw.substring(0, separator) else raw
            val body = if (separator >= 0) raw.substring(separator + 4) else ""
            val lines = head.split("\r\n")
            val status = lines.first().split(" ").getOrNull(1)?.toIntOrNull() ?: -1
            val parsedHeaders = lines.drop(1).mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) {
                    null
                } else {
                    line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
                }
            }.toMap()
            return HttpResult(status, parsedHeaders, body)
        }
    }

    private fun authorize(server: TestServer): HttpResult =
        request(server.port, "GET", server.authPath())

    private fun receiverKeyFrom(pageHtml: String): String {
        val match = Regex("var inlineKey = \"([0-9a-f]+)\";").find(pageHtml)
        assertNotNull(match, "authorize page should deliver a receiver key")
        return match.groupValues[1]
    }
}
