package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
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
import kotlin.test.assertTrue

/**
 * K6.29-B6：严格标题/版本门禁、Top1 原唱排序、并发搜索快照与跨平台 ID 最佳补全测试。
 *
 * 全部驱动真实 [StellarWaveProvider] 与 [org.feeluown.mobile.TrackIdentityAnchor]，
 * fake 只替换渐进搜索输入流；不触真实网络、不伪造播放证据。
 */
class K629SearchRankingAndEnrichmentTest {

    private fun hit(
        platform: AggregatePlatform,
        songId: String,
        title: String,
        artist: String,
        durationMs: Long = 260_000L,
        album: String = "原版专辑",
    ) = AggregateSongHit(
        platform = platform,
        songId = songId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
    )

    private fun outcome(
        platform: AggregatePlatform,
        vararg hits: AggregateSongHit,
    ) = AggregatePlatformSearch.PlatformSearchOutcome(platform = platform, hits = hits.toList())

    private fun provider(
        scope: CoroutineScope,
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
        clock = { 0L },
        backgroundScopeOverride = scope,
    )

    @Test
    fun `显式歌手Top1不再选同歌手错歌腻味`() = runTest {
        val original = hit(AggregatePlatform.QQMusic, "QQ_SUIYUE", "岁月神偷", "金玟岐", 268_000L)
        val wrong = hit(AggregatePlatform.Kugou, "KG_NIWEI", "腻味", "金玟岐", 250_000L)
        val provider = provider(this) {
            flowOf(
                outcome(AggregatePlatform.Kugou, wrong),
                outcome(AggregatePlatform.QQMusic, original),
                outcome(AggregatePlatform.Netease, hit(AggregatePlatform.Netease, "WY_NIWEI", "腻味", "金玟岐", 250_000L)),
            )
        }
        val result = provider.search("岁月神偷 金玟岐")
        assertEquals("岁月神偷", result.tracks.first().title, "同歌手错歌《腻味》不得抢 Top1")
        assertEquals("金玟岐", result.tracks.first().artists)
    }

    @Test
    fun `纯歌名夜曲Top1不再被月半小夜曲压过`() = runTest {
        val jay = hit(AggregatePlatform.QQMusic, "QQ_YEQU", "夜曲", "周杰伦", 226_000L)
        val lmk = hit(AggregatePlatform.Kugou, "KG_YEBAN", "月半小夜曲", "李克勤", 262_000L)
        val provider = provider(this) {
            flowOf(
                outcome(AggregatePlatform.Kugou, lmk),
                outcome(AggregatePlatform.Netease, hit(AggregatePlatform.Netease, "WY_YEBAN", "月半小夜曲", "李克勤", 262_000L)),
                outcome(AggregatePlatform.Kuwo, hit(AggregatePlatform.Kuwo, "KW_YEBAN", "月半小夜曲", "李克勤", 262_000L)),
                outcome(AggregatePlatform.QQMusic, jay),
                outcome(AggregatePlatform.Kugou, hit(AggregatePlatform.Kugou, "KG_YEQU", "夜曲", "周杰伦", 226_000L)),
            )
        }
        val result = provider.search("夜曲")
        assertEquals("夜曲", result.tracks.first().title, "2 字歌名《夜曲》不得被《月半小夜曲》子串撞车压过")
        assertEquals("周杰伦", result.tracks.first().artists)
        assertFalse(result.tracks.first().providerTags.contains("翻唱"), "纯歌名不得把周杰伦原版贴成翻唱")
    }

    @Test
    fun `纯歌名模特与富士山下Top1不选李白与爱情转移`() = runTest {
        val provider = provider(this) { keyword ->
            when (keyword) {
                "模特" -> flowOf(
                    outcome(AggregatePlatform.QQMusic, hit(AggregatePlatform.QQMusic, "Q_LB", "李白", "李荣浩", 266_000L)),
                    outcome(AggregatePlatform.Kugou, hit(AggregatePlatform.Kugou, "K_LB", "李白", "李荣浩", 266_000L)),
                    outcome(AggregatePlatform.QQMusic, hit(AggregatePlatform.QQMusic, "Q_MT", "模特", "李荣浩", 250_000L)),
                    outcome(AggregatePlatform.Kugou, hit(AggregatePlatform.Kugou, "K_MT", "模特", "李荣浩", 250_000L)),
                )
                else -> flowOf(
                    outcome(AggregatePlatform.QQMusic, hit(AggregatePlatform.QQMusic, "Q_AQZZ", "爱情转移", "陈奕迅", 258_000L)),
                    outcome(AggregatePlatform.Kugou, hit(AggregatePlatform.Kugou, "K_AQZZ", "爱情转移", "陈奕迅", 258_000L)),
                    outcome(AggregatePlatform.QQMusic, hit(AggregatePlatform.QQMusic, "Q_FSXS", "富士山下", "陈奕迅", 258_000L)),
                    outcome(AggregatePlatform.Kugou, hit(AggregatePlatform.Kugou, "K_FSXS", "富士山下", "陈奕迅", 258_000L)),
                )
            }
        }
        val model = provider.search("模特")
        assertEquals("模特", model.tracks.first().title, "《模特》查询不得被《李白》压过")
        val fuji = provider.search("富士山下")
        assertEquals("富士山下", fuji.tracks.first().title, "《富士山下》查询不得被《爱情转移》压过")
    }

    @Test
    fun `纯歌名Top1为女声变体时不返回变体且打变体标签`() = runTest {
        val variant = hit(AggregatePlatform.QQMusic, "Q_VAR", "晴天 (女声版)", "某歌手", 265_000L)
        val dj = hit(AggregatePlatform.Kugou, "K_DJ", "晴天 (DJ 阿若版)", "某DJ", 240_000L)
        val original = hit(AggregatePlatform.QQMusic, "Q_ORIG", "晴天", "周杰伦", 269_000L)
        val provider = provider(this) {
            flowOf(
                outcome(AggregatePlatform.Kugou, dj),
                outcome(AggregatePlatform.QQMusic, variant),
                outcome(AggregatePlatform.Netease, hit(AggregatePlatform.Netease, "WY_VAR", "晴天 (女声版)", "某歌手", 265_000L)),
                outcome(AggregatePlatform.QQMusic, original),
                outcome(AggregatePlatform.Kugou, hit(AggregatePlatform.Kugou, "K_ORIG", "晴天", "周杰伦", 269_000L)),
            )
        }
        val result = provider.search("晴天")
        val top = result.tracks.first()
        assertEquals("晴天", top.title, "女声版/DJ 版不得占据 Top1")
        assertEquals("周杰伦", top.artists)
        assertTrue(result.tracks.any { it.providerTags.contains("变体") }, "变体条目应如实打「变体」标签")
        assertTrue(result.tracks.any { it.providerTags.contains("Remix") }, "DJ 版应如实打「Remix」标签")
    }

    private fun nativeTrack(platform: AggregatePlatform, id: String) = MusicTrack(
        id = "${platform.id}:$id",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
        sourceType = TrackSourceType.Provider,
        providerId = "${platform.id}:$id",
        durationMs = 269_000L,
    )

    @Test
    fun `同平台补全选最佳匹配而非第一个isBindable`() = runTest {
        // 4 字标题严格子串得分 0.45（先到），精确标题得分 0.5（后到），两者均通过 isBindable。
        val weaker = hit(AggregatePlatform.QQMusic, "QQ_WEAK", "很久以后 (前奏)", "周杰伦", 269_000L)
        val exact = hit(AggregatePlatform.QQMusic, "QQ_EXACT", "很久以后", "周杰伦", 269_000L)
        val provider = provider(this) {
            flowOf(outcome(AggregatePlatform.QQMusic, weaker, exact))
        }
        val track = nativeTrack(AggregatePlatform.Netease, "347230").copy(
            title = "很久以后",
            durationMs = 269_000L,
        )
        provider.resolveUsingAggregatePool(track, emptySet(), "hq<>")
        val cached = provider.cachedPlatformIds(track)
        assertEquals("QQ_EXACT", cached[AggregatePlatform.QQMusic], "同平台多个可绑定候选应选身份分最高者")
    }

    @Test
    fun `同一关键词并发三次search各自拿全所有平台outcomes不互相抢消息`() = runTest {
        val platforms = listOf(
            AggregatePlatform.Kugou, AggregatePlatform.Kuwo, AggregatePlatform.QQMusic, AggregatePlatform.Netease,
        )
        val provider = provider(this) { keyword ->
            flow {
                platforms.forEachIndexed { index, platform ->
                    delay(40L + index * 30L)
                    emit(outcome(
                        platform,
                        hit(platform, "${platform.id}_${keyword.hashCode()}", "晴天", "周杰伦", 269_000L),
                    ))
                }
            }
        }
        val jobs = (1..3).map { async { provider.search("晴天") } }
        val results = jobs.map { it.await() }
        val expectedPlatformIds = setOf(
            AggregatePlatform.Kugou, AggregatePlatform.Kuwo, AggregatePlatform.QQMusic, AggregatePlatform.Netease,
        ).map { it.id }.toSet()
        results.forEachIndexed { index, result ->
            val actual = result.tracks.mapNotNull { it.providerId?.split(':')?.getOrNull(1) }.toSet()
            assertEquals(expectedPlatformIds, actual)
            assertTrue(actual == expectedPlatformIds, "第 $index 次并发 search 必须拿全所有平台结果，不得因 Channel 抢消息漏平台")
        }
    }
}
