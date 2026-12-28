package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.27-B5：身份去撞车、Top1 防翻唱、追赶窗口时序与缓存防污染回归测试。
 *
 * 对应计划书 B1~B4 的六项必写场景，全部走真实 [StellarWaveProvider.search] 与缓存路径，
 * 用可控 MockEngine 延迟替代真实网络，避免 flaky。
 */
class K627IdentityAndCacheAntiPoisonTest {

    private fun neteaseSongJson(id: Long, name: String, artist: String, duration: Long = 221_000L, album: String = "遇见") =
        """{"id":$id,"name":"$name","duration":$duration,"artists":[{"name":"$artist"}],"album":{"name":"$album"}}"""

    private fun qqSongJson(mid: String, name: String, artist: String, interval: Int = 221, album: String = "遇见") =
        """{"songmid":"$mid","songname":"$name","singer":[{"name":"$artist"}],"interval":$interval,"albumname":"$album"}"""

    private fun kugouSongJson(hash: String, name: String, artist: String, duration: Int = 221, album: String = "遇见") =
        """{"FileHash":"$hash","SongName":"$name","SingerName":"$artist","Duration":$duration,"AlbumName":"$album"}"""

    private fun kuwoSongJson(id: String, name: String, artist: String, duration: String = "221", album: String = "遇见") =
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

        private val client: HttpClient = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val url = request.url.toString()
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
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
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

    private fun track(identity: String, title: String, artist: String) = MusicTrack(
        id = identity,
        title = title,
        artists = artist,
        album = "遇见",
        source = StellarWaveProvider.ID,
        sourceType = TrackSourceType.Provider,
        durationMs = 221_000L,
    )

    @Test
    fun `B5_1_歌名撞歌手字段落tier2不进Top1`() = runBlocking {
        val fx = Fixture().apply {
            // 假原唱：歌手字段恰好等于歌名「告白气球」
            qqHits = listOf(qqSongJson("FAKE_MID", "告白气球", "告白气球", interval = 215, album = "告白气球"))
            kugouHits = listOf(kugouSongJson("REAL_HASH", "告白气球", "周杰伦", duration = 215, album = "叶惠美"))
        }
        val result = fx.provider().search("告白气球 周杰伦")
        assertTrue(result.tracks.isNotEmpty())
        val top1 = result.tracks.first()
        assertEquals("周杰伦", top1.artists, "撞车条目不得进 Top1，实际=$top1")
        val fake = result.tracks.firstOrNull { it.id.endsWith("FAKE_MID") }
        assertNotNull(fake, "撞车条目可保留在列表尾部供手动选择")
        assertTrue(
            fake.providerTags.contains("翻唱") || fake.providerTags.contains("合辑"),
            "歌名撞歌手字段的条目必须打非原唱标签，实际=${fake.providerTags}",
        )
    }

    @Test
    fun `B5_2_词序对称两种查询都把周杰伦原唱排Top1`() = runBlocking {
        for (query in listOf("周杰伦 晴天", "晴天 周杰伦")) {
            val fx = Fixture().apply {
                qqHits = listOf(qqSongJson("0039MnYb0qxYhV", "晴天", "周杰伦", interval = 269, album = "叶惠美"))
                neteaseHits = listOf(neteaseSongJson(3443412579L, "晴天", "Lucky小爱", duration = 269_000L, album = "翻唱集"))
            }
            val result = fx.provider().search(query)
            assertEquals("周杰伦", result.tracks.firstOrNull()?.artists, "$query Top1 必须是周杰伦原唱")
        }
    }

    @Test
    fun `B5_3_合辑直播串打合辑标签且不进Top1`() = runBlocking {
        val fx = Fixture().apply {
            qqHits = listOf(
                qqSongJson("DIRTY_MID", "遇见", "船长—每晚8点弹唱直播,孙燕姿", interval = 221),
            )
            kugouHits = listOf(kugouSongJson("CLEAN_HASH", "遇见", "孙燕姿", duration = 221))
        }
        val result = fx.provider().search("遇见 孙燕姿")
        assertEquals("孙燕姿", result.tracks.firstOrNull()?.artists, "合辑/直播串不得进 Top1")
        val dirty = result.tracks.firstOrNull { it.id.endsWith("DIRTY_MID") }
        assertNotNull(dirty)
        assertTrue(
            dirty.providerTags.contains("合辑") || dirty.providerTags.contains("翻唱"),
            "合辑/直播串必须打非原唱标签，实际=${dirty.providerTags}",
        )
    }

    @Test
    fun `B5_4_先写干净原唱再写合辑不污染原唱组songId`() = runBlocking {
        val fx = Fixture().apply {
            qqHits = listOf(qqSongJson("CLEAN_TX", "遇见", "孙燕姿"))
            neteaseHits = listOf(neteaseSongJson(1001L, "遇见", "孙燕姿"))
            kugouHits = listOf(kugouSongJson("CLEAN_KG", "遇见", "孙燕姿"))
        }
        val provider = fx.provider()
        provider.search("遇见 孙燕姿")
        val cleanTrack = track("tx:CLEAN_TX", "遇见", "孙燕姿")
        val before = provider.cachedPlatformIds(cleanTrack)
        assertEquals("CLEAN_TX", before[AggregatePlatform.QQMusic])
        assertEquals("1001", before[AggregatePlatform.Netease])
        assertEquals("CLEAN_KG", before[AggregatePlatform.Kugou])

        // 第二批写入合辑/直播串条目，使用不同 songId，不得覆盖干净原唱组映射。
        fx.qqHits = listOf(qqSongJson("DIRTY_TX", "遇见", "船长—每晚8点弹唱直播,孙燕姿"))
        fx.neteaseHits = listOf(neteaseSongJson(2002L, "遇见", "Jxbb;孙燕姿"))
        fx.kugouHits = emptyList()
        provider.search("遇见 孙燕姿")
        val after = provider.cachedPlatformIds(cleanTrack)
        assertEquals("CLEAN_TX", after[AggregatePlatform.QQMusic], "QQ 原唱 ID 不得被合辑覆盖")
        assertEquals("1001", after[AggregatePlatform.Netease], "网易原唱 ID 不得被多歌手串覆盖")
        assertEquals("CLEAN_KG", after[AggregatePlatform.Kugou])
        assertFalse(after.values.contains("DIRTY_TX"))
        assertFalse(after.values.contains("2002"))
    }

    private fun outcome(
        platform: AggregatePlatform,
        songId: String,
        title: String,
        artist: String,
    ) = AggregatePlatformSearch.PlatformSearchOutcome(
        platform = platform,
        hits = listOf(
            AggregateSongHit(
                platform = platform,
                songId = songId,
                title = title,
                artist = artist,
                album = "叶惠美",
                durationMs = 269_000L,
            ),
        ),
    )

    /** 构造按虚拟时钟 delay 后依次发出各平台 outcome 的可控渐进搜索流。 */
    private fun progressiveFlow(
        vararg timed: Pair<Long, AggregatePlatformSearch.PlatformSearchOutcome>,
    ): Flow<AggregatePlatformSearch.PlatformSearchOutcome> = flow {
        for ((at, item) in timed) {
            delay(at)
            emit(item)
        }
    }

    private fun virtualProvider(
        clock: () -> Long,
        flowFactory: (String) -> Flow<AggregatePlatformSearch.PlatformSearchOutcome>,
    ) = StellarWaveProvider(
        providerCredentials = InMemoryProviderCredentialStore(),
        dependencies = ProviderRuntimeDependencies(
            http = ProviderHttpClient(HttpClient(MockEngine) {
                engine { addHandler { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) } }
            }),
            credentials = InMemoryProviderCredentialStore(),
        ),
        progressiveSearchOverride = flowFactory,
        clock = clock,
    )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `B5_5_优先平台首回后追赶窗口收到700ms酷狗原唱且不拖满慢平台`() = runTest {
        val cover = outcome(AggregatePlatform.QQMusic, "COVER_MID", "晴天", "Lucky小爱")
        val lateOriginal = outcome(AggregatePlatform.Kugou, "LATE_ORIGINAL_HASH", "晴天", "周杰伦")
        val slowKuwo = outcome(AggregatePlatform.Kuwo, "999999", "晴天", "RyaVocal")
        val provider = virtualProvider(clock = { testScheduler.currentTime }) { keyword ->
            if (keyword == "晴天 周杰伦") {
                // QQ 100ms 非空首回触发 800ms 追赶窗口；酷狗 700ms 原唱在窗口内；酷我 2500ms 超出窗口。
                progressiveFlow(50L to outcome(AggregatePlatform.Netease, "3001", "晴天", "Lucky小爱"),
                    100L to cover, 700L to lateOriginal, 2_500L to slowKuwo)
            } else {
                // B3 补搜查询：只返回翻唱，不引入新的干净原唱。
                progressiveFlow(10L to cover)
            }
        }
        val started = testScheduler.currentTime
        val result = provider.search("晴天 周杰伦")
        val elapsed = testScheduler.currentTime - started
        assertEquals("周杰伦", result.tracks.firstOrNull()?.artists, "700ms 才回的酷狗原唱必须进入结果并排 Top1")
        assertTrue(
            result.tracks.any { it.id.endsWith("LATE_ORIGINAL_HASH") },
            "追赶窗口必须收下 700ms 酷狗原唱",
        )
        // 优先平台 100ms 首回 + 800ms 窗口 = 900ms 退出，不拖满 2500ms 慢平台。
        assertTrue(elapsed >= 850L && elapsed <= 1_050L, "追赶窗口应在 ~900ms 到点退出，实际 ${elapsed}ms")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `B5_6_全部平台同刻完成时快速返回不傻等800ms`() = runTest {
        val provider = virtualProvider(clock = { testScheduler.currentTime }) { keyword ->
            if (keyword == "晴天 周杰伦") {
                progressiveFlow(
                    100L to outcome(AggregatePlatform.QQMusic, "0039MnYb0qxYhV", "晴天", "周杰伦"),
                    100L to outcome(AggregatePlatform.Kugou, "B3A52A7A", "晴天", "周杰伦"),
                )
            } else {
                progressiveFlow(10L to outcome(AggregatePlatform.QQMusic, "0039MnYb0qxYhV", "晴天", "周杰伦"))
            }
        }
        val started = testScheduler.currentTime
        val result = provider.search("晴天 周杰伦")
        val elapsed = testScheduler.currentTime - started
        assertEquals("周杰伦", result.tracks.firstOrNull()?.artists)
        // 所有平台 100ms 收齐即 break，不傻等满 800ms 追赶窗口。
        assertTrue(elapsed <= 200L, "平台已全部收齐应尽快返回，不空等 800ms，实际 ${elapsed}ms")
    }

    @Test
    fun `B5_7_仅翻唱候选补搜后仍无原唱时不伪造tier0`() = runBlocking {
        val fx = Fixture().apply {
            neteaseHits = listOf(neteaseSongJson(4001L, "云烟成雨（cover：房东的猫）", "吃一颗糖,房东的猫", duration = 200_000L, album = "翻唱"))
            qqHits = listOf(qqSongJson("COVER_ONLY", "云烟成雨", "吃一颗糖,房东的猫", interval = 200, album = "翻唱"))
        }
        val result = fx.provider().search("云烟成雨 房东的猫")
        assertTrue(result.tracks.isNotEmpty(), "只搜翻唱时仍保留候选供用户手动选择")
        val tag = result.tracks.first().providerTags
        assertTrue(
            tag.contains("翻唱") || tag.contains("合辑"),
            "无任何干净原唱时首条也必须带非原唱标签，不得伪装成原唱，实际=$tag",
        )
    }
}
