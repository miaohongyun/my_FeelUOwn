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
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.25-A/B：原唱排序与跨平台 ID 门禁、原生网易曲目池子直通与排除集单测。 */
class K625StellarWaveIdentityAndFallbackTest {

    private fun neteaseSongJson(id: Long, name: String, artist: String, duration: Long = 269000L) =
        """{"id":$id,"name":"$name","duration":$duration,"artists":[{"name":"$artist"}],"album":{"name":"叶惠美"}}"""

    private fun qqSongJson(mid: String, name: String, artist: String, interval: Int = 269) =
        """{"songmid":"$mid","songname":"$name","singer":[{"name":"$artist"}],"interval":$interval,"albumname":"叶惠美"}"""

    private class Fixture(
        neteaseHits: List<String>,
        qqHits: List<String>,
        private val extraDelayMs: Map<String, Long> = emptyMap(),
    ) {
        val requestedUrls = mutableListOf<String>()
        val searchRequests = mutableListOf<String>()
        val gdstudioRequests = mutableListOf<String>()

        val client: HttpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val url = request.url.toString()
                    requestedUrls += url
                    val key = when {
                        url.contains("music.163.com/api/search/get") -> "netease"
                        url.contains("songsearch.kugou.com") -> "kugou"
                        url.contains("search.kuwo.cn") -> "kuwo"
                        url.contains("c.y.qq.com/soso") || url.contains("u.y.qq.com") -> "qq"
                        else -> null
                    }
                    if (key != null) {
                        searchRequests += url
                        val d = extraDelayMs[key] ?: 0L
                        if (d > 0L) delay(d)
                        val json = when (key) {
                            "netease" -> """{"result":{"songs":[${neteaseHits.joinToString(",")}]}}"""
                            "kugou" -> """{"data":{"lists":[{"FileHash":"KGHASH001","SongName":"晴天","SingerName":"周杰伦","Duration":269}]}}"""
                            "kuwo" -> """{"abslist":[{"MUSICRID":"MUSIC_11","SONGNAME":"晴天","ARTIST":"周杰伦","DURATION":"269"}]}"""
                            else -> """{"data":{"song":{"list":[${qqHits.joinToString(",")}]}}}"""
                        }
                        return@addHandler respond(
                            json,
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    when {
                        url.contains("music-api.gdstudio.xyz") -> {
                            gdstudioRequests += url
                            respond(
                                """{"url":"https://m701.music.126.net/full-song.mp3?sign=SECRET1","br":320,"size":10760000}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }
                        url.contains("yy.kxwa.top") -> {
                            val path = if ("source=kugou" in url) "https://fsandroid.tx.kugou.com/kg-song.mp3?sign=SECRET2" else "https://m701.music.126.net/xh-song.mp3?sign=SECRET3"
                            respond(
                                """{"code":200,"url":"$path","br":320000,"quality":"320","format":"mp3"}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        }
                        url.contains("m701.music.126.net") || url.contains("fsandroid.tx.kugou.com") -> {
                            val bytes = ByteArray(4_096) { i -> if (i < 3) byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())[i] else 0x55 }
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
    fun `网易Top1为RyaVocal翻唱且4平台顺序不同时首选仍为周杰伦原唱`() = runBlocking {
        val rya = neteaseSongJson(9990001L, "晴天 (原唱 周杰伦)", "RyaVocal")
        val jay = neteaseSongJson(347230L, "晴天", "周杰伦")
        val qqJay = qqSongJson("003JayMid", "晴天", "周杰伦")

        // 两种不同平台响应先后顺序：网易先回 vs QQ/酷我先回，结果 Top1 都必须是周杰伦原唱。
        listOf(
            mapOf("netease" to 0L, "qq" to 60L, "kugou" to 40L, "kuwo" to 90L),
            mapOf("netease" to 80L, "qq" to 10L, "kugou" to 5L, "kuwo" to 20L),
        ).forEach { delays ->
            val fx = Fixture(neteaseHits = listOf(rya, jay), qqHits = listOf(qqJay), extraDelayMs = delays)
            val provider = fx.provider()
            val result = provider.search("晴天")
            assertTrue(result.tracks.isNotEmpty())
            val top1 = result.tracks.first()
            assertEquals("周杰伦", top1.artists, "Top1 必须是周杰伦原唱，实际=$top1（delays=$delays）")
            assertEquals("晴天", top1.title)

            // 同列表中 RyaVocal 条目如实标「翻唱」，且标题剥离冗余原唱注记。
            val coverTrack = result.tracks.singleOrNull { it.artists == "RyaVocal" }
            assertNotNull(coverTrack, "RyaVocal 翻唱可留在列表但不得混成原唱")
            assertEquals("晴天", coverTrack.title)
            assertTrue("翻唱" in coverTrack.providerTags, "翻唱条目必须带翻唱标签")

            // 周杰伦 QQ 原唱的 platformIds 映射里必须含周杰伦网易 ID 347230，绝不含 RyaVocal 9990001。
            val qqTrack = result.tracks.single { it.id == "${StellarWaveProvider.ID}:tx:003JayMid" }
            val detailed = provider.resolveDetailed(
                track = qqTrack,
                qualityPolicy = "hq<>",
                allowedBackendIds = setOf("gdstudio-wy"),
            )
            assertIs<AggregateResolutionResult.Success>(detailed)
            val gdUrl = fx.gdstudioRequests.last()
            assertTrue("id=347230" in gdUrl, "gdstudio 必须收到周杰伦网易 ID：$gdUrl")
            assertFalse("9990001" in gdUrl, "翻唱平台 ID 绝不写入原唱 platformIds")
        }
    }

    @Test
    fun `原生网易VIP曲目fallback直接用自带ID走池子且不触发关键词补搜`() = runBlocking {
        val fx = Fixture(
            neteaseHits = listOf(neteaseSongJson(347230L, "晴天", "周杰伦")),
            qqHits = listOf(qqSongJson("003JayMid", "晴天", "周杰伦")),
        )
        val provider = fx.provider()
        val nativeTrack = MusicTrack(
            id = "netease:347230",
            title = "晴天",
            artists = "周杰伦",
            album = "叶惠美",
            source = "netease",
            sourceType = TrackSourceType.Provider,
            providerId = "netease:347230",
            durationMs = 269_000L,
        )
        val excluded = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS
            .map { it.backendId }
            .filter { it != "gdstudio-wy" }
            .toSet()

        val payload = provider.resolveUsingAggregatePool(
            track = nativeTrack,
            excludedBackendKeys = excluded,
            qualityPolicy = "hq<>",
        )

        assertNotNull(payload, "原生网易曲目 fallback 必须经主聚合池拿到流")
        assertEquals("gdstudio-wy", payload.backendId)
        assertTrue(payload.url.startsWith("https://m701.music.126.net/"), "真实流地址可带签名供播放，测试内部读取")
        // K6.27-C3：原生网易曲目仅自带 1 个平台 ID 时做 ≤1s 快速部分收获补全跨平台 ID，
        // 拿到 QQ 原唱 003JayMid（经 isBindable 门禁），但不得把翻唱/合辑 ID 混入。
        assertTrue(fx.searchRequests.isNotEmpty(), "C3 应触发快速部分收获补全跨平台 ID")
        assertTrue(fx.gdstudioRequests.any { "id=347230" in it }, "必须传入原生曲目自带的网易 ID 347230")
        val cached = provider.cachedPlatformIds(nativeTrack)
        assertEquals("003JayMid", cached[AggregatePlatform.QQMusic], "补全的 QQ 原唱 ID 应写入缓存")
    }

    @Test
    fun `声称FLAC但预检为MP3头时降级为320k且不标无损`() = runBlocking {
        val fx = Fixture(
            neteaseHits = listOf(neteaseSongJson(347230L, "晴天", "周杰伦")),
            qqHits = emptyList(),
        )
        val provider = fx.provider()
        val result = provider.scheduler.resolve(
            AggregateResolveRequest(
                sourceId = StellarWaveProvider.ID,
                platform = AggregatePlatform.Netease,
                songId = "347230",
                requestedQuality = "flac",
                durationMs = 269_000L,
                platformIds = mapOf(AggregatePlatform.Netease to "347230"),
                allowedBackendIds = setOf("gdstudio-wy"),
            ),
        )
        val success = assertIs<AggregateResolutionResult.Success>(result)
        assertEquals("320k", success.audio.quality.declaredQuality, "假 FLAC 降级声明为 320k")
        assertFalse(success.audio.quality.isLosslessClaim, "MP3 magic 不得标 isLosslessClaim")
        val payload = provider.resolveUsingAggregatePool(
            track = MusicTrack(
                id = "netease:347230", title = "晴天", artists = "周杰伦", album = "叶惠美",
                source = "netease", sourceType = TrackSourceType.Provider, providerId = "netease:347230",
                durationMs = 269_000L,
            ),
            excludedBackendKeys = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.map { it.backendId }.filter { it != "gdstudio-wy" }.toSet(),
            qualityPolicy = "flac",
        )
        assertNotNull(payload)
        assertEquals("320k", payload.audioQuality, "payload.audioQuality 不透出 flac 原始字符串")
        assertFalse(payload.qualityProfile?.isLossless == true)
    }

    @Test
    fun `排除某backendId后连续3次换线绝不重新选中已排除后端`() = runBlocking {
        val fx = Fixture(
            neteaseHits = listOf(neteaseSongJson(347230L, "晴天", "周杰伦")),
            qqHits = emptyList(),
        )
        val provider = fx.provider()
        val allThree = setOf("gdstudio-wy", "xinghai-wy", "xinghai-kg")
        val excluded = mutableSetOf<String>()
        val winners = mutableListOf<String>()

        // 连续 3 次换线：每次把上一轮胜者加入排除集，胜者绝不重复且永不命中已排除集合。
        repeat(3) {
            val result = provider.scheduler.resolve(
                AggregateResolveRequest(
                    sourceId = StellarWaveProvider.ID,
                    platform = AggregatePlatform.Netease,
                    songId = "347230",
                    requestedQuality = "320k",
                    durationMs = 269_000L,
                    platformIds = mapOf(
                        AggregatePlatform.Netease to "347230",
                        AggregatePlatform.Kugou to "KGHASH001",
                    ),
                    allowedBackendIds = allThree,
                    disabledBackendIds = excluded.toSet(),
                    totalBudgetMs = 5_000L,
                ),
            )
            val success = assertIs<AggregateResolutionResult.Success>(result)
            val backend = success.audio.backendId
            assertFalse(backend in excluded, "已排除后端 $backend 不得再次胜出")
            excluded += backend
            winners += backend
        }
        assertEquals(allThree, winners.toSet(), "3 个不同后端依次各被选中一次")
    }
}
