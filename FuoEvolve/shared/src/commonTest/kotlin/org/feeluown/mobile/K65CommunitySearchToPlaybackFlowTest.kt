package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.5：三个已验收独立替代 Provider 与试听 Provider 的
 * 生产搜索 → 稳定身份 → 播放前重取链路（Mock 验证，非真实网络）。
 *
 * 真实网络验证由各 Provider 模块的 opt-in 测试负责；本测试证明它们
 * 已真实进入 KotlinProviderRepository / ProviderSearchRepository /
 * PlaybackProviderSourcePort 的既有接线，而不是只注册了工厂。
 */
class K65CommunitySearchToPlaybackFlowTest {

    private val audiusSearch = """
        {"data":[{"id":"937qObw","title":"Open Wide","duration":166,"is_streamable":true,"is_available":true,"permalink":"/iLLPeTiLL/open-wide","license":null,"user":{"name":"@iLLPeTiLL"},"artwork":{"480x480":"https://cdn.example/audius.jpg"}}]}
    """.trimIndent()
    private val audiusDetail = """
        {"data":{"id":"937qObw","title":"Open Wide (fresh)","duration":166,"is_streamable":true,"is_available":true,"permalink":"/iLLPeTiLL/open-wide","license":null,"user":{"name":"@iLLPeTiLL"},"artwork":{"480x480":"https://cdn.example/audius.jpg"}}}
    """.trimIndent()
    private val ccMixterSearch = """
        [{"upload_id":71581,"upload_name":"Valley Breeze","user_name":"Javolenus","file_page_url":"https://ccmixter.org/files/Javolenus/71581","license_url":"https://creativecommons.org/licenses/by-nc/4.0/","license_name":"Attribution Noncommercial (4.0)","files":[{"file_nicname":"mp3","file_format_info":{"mime_type":"audio/mpeg","ps":"3:01"},"download_url":"https://ccmixter.org/content/Javolenus/Valley_Breeze.mp3"}]}]
    """.trimIndent()
    private val ccMixterDetail = """
        [{"upload_id":71581,"upload_name":"Valley Breeze (fresh)","user_name":"Javolenus","file_page_url":"https://ccmixter.org/files/Javolenus/71581","license_url":"https://creativecommons.org/licenses/by-nc/4.0/","license_name":"Attribution Noncommercial (4.0)","files":[{"file_nicname":"mp3","file_format_info":{"mime_type":"audio/mpeg","ps":"3:01"},"download_url":"https://ccmixter.org/content/Javolenus/Valley_Breeze.mp3?fresh=1"}]}]
    """.trimIndent()
    private val openAudioSearch = """
        {"results":[{"id":522745,"title":"Piano theme","content_category":"music","is_playable":true,"license":"cc-by-4.0","listen_url":"/api/v2/listen/c56eabe5/","uploads":[{"duration":342,"listen_url":"/api/v2/listen/c56eabe5/?upload=9fd428a7"}],"artist_credit":[{"credit":"Tcarisland"}],"album":{"title":"Piano"}}]}
    """.trimIndent()
    private val openAudioDetail = """
        {"id":522745,"title":"Piano theme (fresh)","content_category":"music","is_playable":true,"license":"cc-by-4.0","listen_url":"/api/v2/listen/c56eabe5/","uploads":[{"duration":342,"listen_url":"/api/v2/listen/c56eabe5/?upload=9fd428a7"}],"artist_credit":[{"credit":"Tcarisland"}],"album":{"title":"Piano"}}
    """.trimIndent()
    private val itunesSearch = """
        {"resultCount":1,"results":[{"kind":"song","trackId":1441626752,"trackName":"屋頂","artistName":"Landy Wen & Jay Chou","collectionName":"有點野","trackTimeMillis":225000,"previewUrl":"https://audio-ssl.itunes.apple.com/preview.m4a","trackViewUrl":"https://music.apple.com/us/album/1441626579?i=1441626752","artworkUrl100":"https://is1.mzstatic.com/100x100bb.jpg"}]}
    """.trimIndent()
    private val itunesLookup = """
        {"resultCount":1,"results":[{"kind":"song","trackId":1441626752,"trackName":"屋頂","artistName":"Landy Wen & Jay Chou","collectionName":"有點野","trackTimeMillis":225000,"previewUrl":"https://audio-ssl.itunes.apple.com/preview.m4a?fresh=1","trackViewUrl":"https://music.apple.com/us/album/1441626579?i=1441626752","artworkUrl100":"https://is1.mzstatic.com/100x100bb.jpg"}]}
    """.trimIndent()

    private fun MockRequestHandleScope.json(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))

    /** 按 URL 路由到四个来源的搜索与详情夹具，并记录所有请求 URL。 */
    private fun repository(requests: MutableList<String>, failCcMixter: Boolean = false): Pair<KotlinProviderRepository, HttpClient> {
        val raw = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requests += url
                when {
                    url.startsWith("https://api.audius.co/v1/tracks/search") -> json(audiusSearch)
                    url.startsWith("https://api.audius.co/v1/tracks/937qObw") -> json(audiusDetail)
                    url.startsWith("https://ccmixter.org/api/query") && url.contains("ids=71581") -> json(ccMixterDetail)
                    url.startsWith("https://ccmixter.org/api/query") ->
                        if (failCcMixter) respond("boom", HttpStatusCode.InternalServerError) else json(ccMixterSearch)
                    url.startsWith("https://open.audio/api/v2/tracks/522745/") -> json(openAudioDetail)
                    url.startsWith("https://open.audio/api/v2/tracks/") -> json(openAudioSearch)
                    url.startsWith("https://itunes.apple.com/search") -> json(itunesSearch)
                    url.startsWith("https://itunes.apple.com/lookup") -> json(itunesLookup)
                    else -> respond("unexpected: $url", HttpStatusCode.NotFound)
                }
            },
        )
        val repo = createKotlinProviderRepository(
            http = ProviderHttpClient(raw),
            credentials = InMemoryProviderCredentialStore(),
            dynamicProviders = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
            searchTimeoutMillis = 0L, // runTest 虚拟时钟 + MockEngine：禁用单源超时避免误触发
        )
        return repo to raw
    }

    @Test
    fun audiusSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("changqing-independent"))
            val track = repo.searchAll("open wide", null).tracks.single()
            assertEquals("changqing-independent:937qObw", track.id)
            assertEquals("changqing-independent", track.source)
            assertTrue(track.providerName?.contains("Audius") == true)

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(requests.any { it.startsWith("https://api.audius.co/v1/tracks/937qObw") }, "播放前必须重取详情")
            assertEquals(
                "https://api.audius.co/v1/tracks/937qObw/stream?app_name=feeluown",
                payload.url,
            )
            assertEquals("Open Wide (fresh)", payload.title)
            assertEquals("changqing-independent", payload.source)
        } finally {
            client.close()
        }
    }

    @Test
    fun ccMixterSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("stellarwave-independent"))
            val track = repo.searchAll("jazz", null).tracks.single()
            assertEquals("stellarwave-independent:71581", track.id)
            assertEquals("stellarwave-independent", track.source)
            assertTrue(track.providerTags.contains("cc:BY-NC"))

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(requests.any { it.contains("ids=71581") }, "播放前必须重取详情")
            assertEquals("https://ccmixter.org/content/Javolenus/Valley_Breeze.mp3?fresh=1", payload.url)
            assertEquals("https://ccmixter.org/", payload.headers["Referer"])
            assertEquals("stellarwave-independent", payload.source)
        } finally {
            client.close()
        }
    }

    @Test
    fun openAudioSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("yuanli-independent"))
            val track = repo.searchAll("piano", null).tracks.single()
            assertEquals("yuanli-independent:522745", track.id)
            assertEquals("yuanli-independent", track.source)
            assertTrue(track.providerTags.contains("cc:BY"))

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(requests.any { it.endsWith("/api/v2/tracks/522745/") }, "播放前必须重取详情")
            assertEquals("https://open.audio/api/v2/listen/c56eabe5/", payload.url)
            assertEquals("yuanli-independent", payload.source)
        } finally {
            client.close()
        }
    }

    @Test
    fun previewProviderFlowsThroughRepositoryButKeepsPreviewIdentity() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("nianxin-preview"))
            val track = repo.searchAll("屋顶", null).tracks.single()
            assertEquals("nianxin-preview:1441626752", track.id)
            assertEquals(30_000L, track.durationMs, "试听源时长必须如实显示 30 秒")
            assertTrue(track.providerTags.contains("preview-only"))

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(requests.any { it.startsWith("https://itunes.apple.com/lookup") }, "播放前必须重取 lookup")
            assertEquals("https://audio-ssl.itunes.apple.com/preview.m4a?fresh=1", payload.url)
            assertEquals(30_000L, payload.durationMs)
            assertEquals("nianxin-preview", payload.source)
        } finally {
            client.close()
        }
    }

    @Test
    fun singleProviderFailureDoesNotHideOtherProviderResults() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests, failCcMixter = true)
        try {
            repo.updateEnabledProviders(setOf("changqing-independent", "stellarwave-independent"))
            val result = repo.searchAll("open wide", null)
            assertEquals(1, result.tracks.size, "单个来源 500 不得吞掉其它来源结果")
            assertEquals("changqing-independent:937qObw", result.tracks.single().id)
            assertNotNull(result.failure)
            assertEquals("stellarwave-independent", result.failure?.providerId)
            assertEquals(ProviderFailureKind.UpstreamContractChanged, result.failure?.kind)
        } finally {
            client.close()
        }
    }
}
