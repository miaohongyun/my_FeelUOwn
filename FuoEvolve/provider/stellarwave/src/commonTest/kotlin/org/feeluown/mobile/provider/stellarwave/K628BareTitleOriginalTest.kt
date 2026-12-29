package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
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
 * K6.28-B5：纯歌名搜索「共识自举反噬」修复测试。
 *
 * 验证纯歌名查询下，自举出的热门翻唱歌手（周深/白静晨/方大同）不会给真原唱贴「翻唱」标签，
 * 也不会把真原唱压进 tier 2；有显式歌手锚点时原有严格防翻唱门禁保持不回归。
 */
class K628BareTitleOriginalTest {

    private fun hit(
        platform: AggregatePlatform,
        songId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ) = AggregateSongHit(platform, songId, title, artist, album = "原版专辑", durationMs = durationMs)

    private fun outcome(
        platform: AggregatePlatform,
        songId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ) = AggregatePlatformSearch.PlatformSearchOutcome(
        platform = platform,
        hits = listOf(hit(platform, songId, title, artist, durationMs)),
    )

    private fun provider(flowFactory: (String) -> Flow<AggregatePlatformSearch.PlatformSearchOutcome>) =
        StellarWaveProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            dependencies = ProviderRuntimeDependencies(
                http = ProviderHttpClient(HttpClient(MockEngine) {
                    engine { addHandler { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) } }
                }),
                credentials = InMemoryProviderCredentialStore(),
            ),
            progressiveSearchOverride = flowFactory,
            clock = { 0L },
        )

    @Test
    fun `B5_5_纯歌名红豆王菲原版不被贴翻唱且不沉底`() = runTest {
        val provider = provider {
            flowOf(
                outcome(AggregatePlatform.QQMusic, "WANG_QQ", "红豆", "王菲", 256_000L),
                outcome(AggregatePlatform.Kugou, "WANG_KG", "红豆", "王菲", 256_000L),
                outcome(AggregatePlatform.Netease, "WANG_WY", "红豆", "王菲", 256_000L),
                outcome(AggregatePlatform.QQMusic, "FANG_QQ", "红豆", "方大同", 236_093L),
                outcome(AggregatePlatform.Kugou, "FANG_KG", "红豆", "方大同", 236_093L),
            )
        }
        val results = provider.search("红豆")
        val wangFei = results.tracks.firstOrNull { it.artists.contains("王菲") }
        assertTrue(wangFei != null, "王菲原版必须在结果中")
        assertFalse(wangFei!!.providerTags.contains("翻唱"), "纯歌名不得把王菲原版贴成翻唱")
        assertFalse(wangFei.providerTags.contains("合辑"))
        assertEquals("王菲", results.tracks.first().artists, "跨平台覆盖更高的王菲原版应排 Top1")
    }

    @Test
    fun `B5_5_纯歌名起风了买辣椒也用券原版不带翻唱标签且排最前梯队`() = runTest {
        val provider = provider {
            flowOf(
                outcome(AggregatePlatform.QQMusic, "ZHOU_QQ", "起风了", "周深", 311_485L),
                outcome(AggregatePlatform.Kugou, "ZHOU_KG", "起风了", "周深", 311_485L),
                outcome(AggregatePlatform.Netease, "MAI_WY", "起风了", "买辣椒也用券", 325_000L),
                outcome(AggregatePlatform.QQMusic, "MAI_QQ", "起风了", "买辣椒也用券", 325_000L),
                outcome(AggregatePlatform.Kugou, "MAI_KG", "起风了", "冯沁苑(买辣椒也用券)", 325_000L),
            )
        }
        val results = provider.search("起风了")
        val original = results.tracks.firstOrNull {
            it.artists.contains("买辣椒也用券") || it.artists.contains("冯沁苑")
        }
        assertTrue(original != null, "原版必须在结果中")
        assertFalse(original!!.providerTags.contains("翻唱"), "自举周深为共识歌手不得反手把原版贴翻唱")
        val firstThree = results.tracks.take(3)
        assertTrue(firstThree.any { it.artists.contains("买辣椒也用券") || it.artists.contains("冯沁苑") }, "原版应排在最前梯队")
    }

    @Test
    fun `B5_5_纯歌名晴天Top1为周杰伦`() = runTest {
        val provider = provider {
            flowOf(
                outcome(AggregatePlatform.QQMusic, "JAY_QQ", "晴天", "周杰伦", 269_000L),
                outcome(AggregatePlatform.Kugou, "JAY_KG", "晴天", "周杰伦", 269_000L),
                outcome(AggregatePlatform.Kuwo, "LUCKY_KW", "晴天", "Lucky小爱", 260_000L),
                outcome(AggregatePlatform.Netease, "ZHOU_WY", "晴天", "舟子", 260_000L),
            )
        }
        val results = provider.search("晴天")
        assertEquals("周杰伦", results.tracks.first().artists)
        assertFalse(results.tracks.first().providerTags.contains("翻唱"))
    }

    @Test
    fun `B5_5_显式歌手锚点晴天周杰伦仍把Lucky小爱降权不进Top1`() = runTest {
        val provider = provider {
            flowOf(
                outcome(AggregatePlatform.Kuwo, "LUCKY_KW", "晴天", "Lucky小爱", 260_000L),
                outcome(AggregatePlatform.Kugou, "JAY_KG", "晴天", "周杰伦", 269_000L),
                outcome(AggregatePlatform.QQMusic, "JAY_QQ", "晴天", "周杰伦", 269_000L),
            )
        }
        val results = provider.search("晴天 周杰伦")
        assertEquals("周杰伦", results.tracks.first().artists, "显式歌手锚点防回归")
        val cover = results.tracks.firstOrNull { it.artists.contains("Lucky小爱") }
        assertTrue(cover == null || cover.providerTags.contains("翻唱"), "显式锚点下翻唱仍应被识别并降权")
    }
}
