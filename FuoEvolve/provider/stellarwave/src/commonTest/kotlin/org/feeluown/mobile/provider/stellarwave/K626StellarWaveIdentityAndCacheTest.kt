package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.26-B：无注记翻唱降权、括号别名归组、跨平台 ID 增量补全与边收边存单测。
 */
class K626StellarWaveIdentityAndCacheTest {

    private fun neteaseSongJson(id: Long, name: String, artist: String, duration: Long = 269_000L, album: String = "叶惠美") =
        """{"id":$id,"name":"$name","duration":$duration,"artists":[{"name":"$artist"}],"album":{"name":"$album"}}"""

    private fun qqSongJson(
        mid: String,
        name: String,
        artist: String,
        interval: Int = 269,
        album: String = "叶惠美",
    ) = """{"songmid":"$mid","songname":"$name","singer":[{"name":"$artist"}],"interval":$interval,"albumname":"$album"}"""

    private fun kugouSongJson(
        hash: String,
        name: String,
        artist: String,
        duration: Int = 269,
        album: String = "叶惠美",
    ) = """{"FileHash":"$hash","SongName":"$name","SingerName":"$artist","Duration":$duration,"AlbumName":"$album"}"""

    private fun kuwoSongJson(id: String, name: String, artist: String, duration: String = "269", album: String = "叶惠美") =
        """{"MUSICRID":"MUSIC_$id","SONGNAME":"$name","ARTIST":"$artist","DURATION":"$duration","ALBUM":"$album"}"""

    private class Fixture {
        @kotlin.concurrent.Volatile
        var neteaseHits: List<String> = emptyList()

        @kotlin.concurrent.Volatile
        var qqHits: List<String> = emptyList()

        @kotlin.concurrent.Volatile
        var kugouHits: List<String> = emptyList()

        @kotlin.concurrent.Volatile
        var kuwoHits: List<String> = emptyList()

        @kotlin.concurrent.Volatile
        var delays: Map<String, Long> = emptyMap()

        val requestedUrls = mutableListOf<String>()

        val client: HttpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val url = request.url.toString()
                    requestedUrls += url
                    val key = when {
                        url.contains("music.163.com/api/search/get") -> "netease"
                        url.contains("songsearch.kugou.com") -> "kugou"
                        url.contains("search.kuwo.cn") -> "kuwo"
                        url.contains("c.y.qq.com/soso") -> "qq"
                        else -> null
                    }
                    if (key != null) {
                        val d = delays[key] ?: 0L
                        if (d > 0L) delay(d)
                        val json = when (key) {
                            "netease" -> """{"result":{"songs":[${neteaseHits.joinToString(",")}]}}"""
                            "kugou" -> """{"data":{"lists":[${kugouHits.joinToString(",")}]}}"""
                            "kuwo" -> """{"abslist":[${kuwoHits.joinToString(",")}]}"""
                            else -> """{"data":{"song":{"list":[${qqHits.joinToString(",")}]}}}"""
                        }
                        return@addHandler respond(
                            json,
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    when {
                        url.contains("api.vkeys.cn") -> respond(
                            """{"code":0,"message":"访问成功","data":{"kbps":"319kbps","url":"http://ws.stream.qqmusic.qq.com/M800.mp3?guid=0&vkey=SECRET"}}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                        url.contains("ws.stream.qqmusic.qq.com") -> {
                            val bytes = ByteArray(4_096) { i ->
                                if (i < 3) "ID3"[i].code.toByte() else 0x55
                            }
                            respond(
                                bytes,
                                HttpStatusCode.PartialContent,
                                headersOf(
                                    HttpHeaders.ContentType to listOf("audio/mpeg"),
                                    HttpHeaders.ContentRange to listOf("bytes 0-4095/10760000"),
                                ),
                            )
                        }
                        else -> respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                }
            }
        }

        fun provider() = StellarWaveProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            dependencies = ProviderRuntimeDependencies(
                http = ProviderHttpClient(client),
                credentials = InMemoryProviderCredentialStore(),
            ),
        )
    }

    @Test
    fun `无注记翻唱混在结果里Top1仍为周杰伦原唱且QQ与酷狗同组`() = runBlocking {
        val fx = Fixture().apply {
            neteaseHits = listOf(
                neteaseSongJson(9990001L, "晴天 (原唱 周杰伦)", "RyaVocal", album = "翻唱集"),
                neteaseSongJson(3465688742L, "晴天", "Lucky小爱", album = "翻唱集"),
                neteaseSongJson(3443412579L, "晴天", "舟子", album = "翻唱集"),
            )
            qqHits = listOf(qqSongJson("0039MnYb0qxYhV", "晴天", "周杰伦"))
            kugouHits = listOf(kugouSongJson("B3A52A7A958BF0AED0EBFBA2E9A818B7", "晴天", "周杰伦"))
            kuwoHits = listOf(kuwoSongJson("228908", "晴天", "周杰伦"))
        }
        val provider = fx.provider()
        val result = provider.search("晴天")

        assertTrue(result.tracks.isNotEmpty())
        val top1 = result.tracks.first()
        assertEquals("周杰伦", top1.artists, "Top1 必须是周杰伦原唱，实际=$top1")
        assertEquals("晴天", top1.title)

        val topThree = result.tracks.take(3)
        assertTrue(topThree.all { it.artists == "周杰伦" }, "前 3 名必须都是周杰伦原唱卡片：$topThree")
        assertTrue(topThree.none { "翻唱" in it.providerTags }, "原唱卡片不得带翻唱标签：$topThree")

        // 无注记翻唱 Lucky小爱 / 舟子 与带注记 RyaVocal 都必须如实标「翻唱」且不混进 Top1。
        for (coverArtist in listOf("RyaVocal", "Lucky小爱", "舟子")) {
            val coverTrack = result.tracks.singleOrNull { it.artists == coverArtist }
            assertNotNull(coverTrack, "$coverArtist 翻唱条目应保留在列表下方")
            assertTrue("翻唱" in coverTrack.providerTags, "$coverArtist 必须带翻唱标签，实际=${coverTrack.providerTags}")
            assertEquals("晴天", coverTrack.title)
        }

        // QQ mid 与酷狗 hash 必须收进同一组 platformIds；网易翻唱 ID 绝不混入原唱映射。
        val cached = provider.cachedPlatformIds(top1)
        assertEquals("0039MnYb0qxYhV", cached[AggregatePlatform.QQMusic], "QQ mid 必须入组：$cached")
        assertEquals(
            "B3A52A7A958BF0AED0EBFBA2E9A818B7",
            cached[AggregatePlatform.Kugou],
            "酷狗 hash 必须与 QQ 同组：$cached",
        )
        assertEquals("228908", cached[AggregatePlatform.Kuwo], "酷我 ID 同组：$cached")
        assertNull(cached[AggregatePlatform.Netease], "网易翻唱 ID 不得写入周杰伦原唱映射：$cached")

        val luckyTrack = result.tracks.single { it.artists == "Lucky小爱" }
        val luckyCached = provider.cachedPlatformIds(luckyTrack)
        assertEquals(mapOf(AggregatePlatform.Netease to "3465688742"), luckyCached, "翻唱组只含自身平台 ID")
    }

    @Test
    fun `不同平台专辑名不同不拆组丢ID`() = runBlocking {
        val fx = Fixture().apply {
            qqHits = listOf(qqSongJson("0039MnYb0qxYhV", "晴天", "周杰伦", album = "叶惠美"))
            kugouHits = listOf(kugouSongJson("KGHASH-ALBUM-DIFF", "晴天", "周杰伦", album = "叶惠美 (Album)"))
        }
        val provider = fx.provider()
        val result = provider.search("晴天 周杰伦")
        val qqTrack = result.tracks.single { it.id == "${StellarWaveProvider.ID}:tx:0039MnYb0qxYhV" }
        val cached = provider.cachedPlatformIds(qqTrack)
        assertEquals("0039MnYb0qxYhV", cached[AggregatePlatform.QQMusic])
        assertEquals(
            "KGHASH-ALBUM-DIFF",
            cached[AggregatePlatform.Kugou],
            "酷狗专辑名多了 (Album) 不得拆组丢 ID：$cached",
        )
    }

    @Test
    fun `缓存只有QQ时仍补缺失酷狗与网易ID且边收边存`() = runBlocking {
        val fx = Fixture().apply {
            // 阶段一：只有 QQ 返回周杰伦原唱，缓存只含 QQ mid。
            qqHits = listOf(qqSongJson("0039MnYb0qxYhV", "晴天", "周杰伦"))
        }
        val provider = fx.provider()
        val phaseOne = provider.search("晴天 周杰伦")
        val qqTrack = phaseOne.tracks.single { it.id == "${StellarWaveProvider.ID}:tx:0039MnYb0qxYhV" }
        assertEquals(
            mapOf(AggregatePlatform.QQMusic to "0039MnYb0qxYhV"),
            provider.cachedPlatformIds(qqTrack),
            "阶段一缓存只应有 QQ mid",
        )

        // 阶段二：酷狗延迟 4s、QQ 100ms、网易 400ms；resolveDetailed 立即起播同时后台补全。
        fx.neteaseHits = listOf(neteaseSongJson(347230L, "晴天", "周杰伦"))
        fx.kugouHits = listOf(kugouSongJson("B3A52A7A958BF0AED0EBFBA2E9A818B7", "晴天", "周杰伦"))
        fx.delays = mapOf("kugou" to 4_000L, "qq" to 100L, "netease" to 400L)

        val detailed = provider.resolveDetailed(
            track = qqTrack,
            qualityPolicy = "320k",
            allowedBackendIds = setOf("vkeys-v3-tx"),
            totalBudgetMs = 3_000L,
        )
        assertIs<AggregateResolutionResult.Success>(detailed, "已有 QQ ID 必须立即起播，不串行等补搜")

        // 等网易（400ms）到达后读取缓存：即使酷狗 4s 未完成，已收到的网易 ID 也已落袋。
        delay(1_500L)
        val cached = provider.cachedPlatformIds(qqTrack)
        assertEquals("0039MnYb0qxYhV", cached[AggregatePlatform.QQMusic], "QQ mid 保持：$cached")
        assertEquals("347230", cached[AggregatePlatform.Netease], "网易 400ms 到达后必须已写入缓存：$cached")
        assertNull(cached[AggregatePlatform.Kugou], "酷狗 4s 未完成，此时不应有酷狗 ID：$cached")

        val diagnostics = provider.enrichmentDiagnosticsSnapshot()
        assertTrue(diagnostics.isNotEmpty(), "补搜必须记录脱敏诊断计数")
        assertTrue(diagnostics.any { it.hitCount > 0 && it.bindableByPlatform.isNotEmpty() })
        assertTrue(
            diagnostics.none { it.query.contains("http") || it.topRejectionReason?.contains("http") == true },
            "诊断记录不得包含 URL：$diagnostics",
        )
        assertFalse(
            fx.requestedUrls.any { it.contains("vkey=") && it.contains("songsearch") },
            "搜索请求不应携带播放签名",
        )
    }
}
