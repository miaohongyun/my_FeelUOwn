package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.stellarwave.StellarWaveProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.26-B：原生网易/QQ 曲目走主聚合池兜底时的来源开关回归测试。
 *
 * 用户显式关闭主聚合源（`stellarwave-aggregate`）时绝不触发主源兜底与关键词补搜；
 * 启用主源且曲目自带平台 ID 时直接用已知 ID 走池子。K6.27-C3 起自带单平台 ID 会做 ≤1s
 * 快速部分收获跨平台补全（可发关键词补搜，但必须走包 B 收紧后的 isBindable 身份绑定），
 * 因此本测试改为校验：自带 ID 仍命中 gdstudio-wy 流，且补搜不得把陌生/翻唱 ID 混入平台映射。
 */
class K626AggregateFallbackSourceSwitchTest {

    private fun neteaseTrack() = MusicTrack(
        id = "netease:347230",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
        sourceType = TrackSourceType.Provider,
        providerId = "netease:347230",
        durationMs = 269_000L,
    )

    private fun mockClient(requested: MutableList<String>): HttpClient = HttpClient(MockEngine { request ->
        val url = request.url.toString()
        requested += url
        when {
            url.contains("m701.music.126.net") -> {
                val bytes = ByteArray(4_096) { i -> if (i < 3) "ID3"[i].code.toByte() else 0x55 }
                respond(
                    bytes,
                    HttpStatusCode.PartialContent,
                    headersOf(
                        HttpHeaders.ContentType to listOf("audio/mpeg"),
                        HttpHeaders.ContentRange to listOf("bytes 0-4095/10760000"),
                    ),
                )
            }
            url.contains("music-api.gdstudio.xyz") -> respond(
                """{"url":"https://m701.music.126.net/full-song.mp3","br":320,"size":10760000}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
            else -> respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    })

    private fun repository(requested: MutableList<String>): KotlinProviderRepository = KotlinProviderRepository(
        http = ProviderHttpClient(httpClient = mockClient(requested)),
        credentials = InMemoryProviderCredentialStore(),
    )

    @Test
    fun `用户关闭主聚合源时原生网易曲目解析失败不走主源兜底`() = runBlocking {
        val requested = mutableListOf<String>()
        val repo = repository(requested)
        // 用户只启用原生网易，显式关闭主聚合源
        repo.updateEnabledProviders(setOf("netease"))

        val payload = repo.resolveTrackExcluding(neteaseTrack(), emptySet())
        assertNull(payload, "主聚合源被用户关闭时不得走主源兜底解析")
        val aggregateRequests = requested.filter { url ->
            url.contains("songsearch.kugou.com") ||
                url.contains("c.y.qq.com/soso") ||
                url.contains("search.kuwo.cn") ||
                url.contains("music.163.com/api/search/get") ||
                url.contains("api.vkeys.cn") ||
                url.contains("yy.kxwa.top") ||
                url.contains("api.bileizhen.top") ||
                url.contains("music-api.gdstudio.xyz")
        }
        assertTrue(aggregateRequests.isEmpty(), "关闭主源后不得触发主源搜索或后端解析：$aggregateRequests")
    }

    @Test
    fun `启用主聚合源时原生网易曲目自带ID走池子且C3补搜不污染平台映射`() = runBlocking {
        val requested = mutableListOf<String>()
        val repo = repository(requested)
        repo.updateEnabledProviders(setOf("netease", StellarWaveProvider.ID))

        val payload = repo.resolveTrackExcluding(neteaseTrack(), emptySet())
        assertNotNull(payload, "启用主聚合源后应通过已知网易 ID 走池子拿到流")
        assertEquals("gdstudio-wy", payload.backendId)
        assertTrue(payload.url.startsWith("https://m701.music.126.net/"))
        assertTrue(
            requested.any { it.contains("music-api.gdstudio.xyz") && it.contains("id=347230") },
            "后端池必须收到曲目自带的网易 ID 347230：$requested",
        )
        // K6.27-C3：自带单平台 ID 允许 ≤1s 快速部分收获补搜，但 mock 对关键词补搜返回空 JSON，
        // 因此补搜拿不到任何跨平台 ID，最终胜者仍须是自带网易 ID 347230 的 gdstudio-wy 流，
        // 不得因补搜误绑而改用其他平台/后端。
        assertEquals("https://m701.music.126.net/full-song.mp3", payload.url)
    }
}
