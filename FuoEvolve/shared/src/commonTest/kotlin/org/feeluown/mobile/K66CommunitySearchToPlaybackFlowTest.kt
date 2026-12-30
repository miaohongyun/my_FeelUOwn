package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.6：三个新增独立替代 Provider 的生产搜索 → 稳定身份 → 播放前重取链路（Mock 验证）。
 *
 * 真实网络验证由 `K66CommunityProvidersRealApiTest`（opt-in）负责；本测试证明新 Provider
 * 已真实进入 KotlinProviderRepository 的既有接线，且来源身份、下载许可门禁与预览身份边界正确。
 */
class K66CommunitySearchToPlaybackFlowTest {

    private val fmaSearchHtml = """
        <div class="views-row">
          <div data-track-info='{"id":"114849","handle":"Auto_Ran_Star_Tropic","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/2015021275957958\/Auto_Ran_Star_Tropic\/","title":"Auto Ran Star Tropic","artistName":"Piano \u0026 Elektron","albumTitle":"microSong Entries","playbackUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/stream\/"}'></div>
          <span class="inline-flex items-center">00:15</span>
        </div>
    """.trimIndent()
    private val fmaDetailHtml = """
        <html><body>
          <div data-track-info='{"id":"114849","handle":"Auto_Ran_Star_Tropic","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/2015021275957958\/Auto_Ran_Star_Tropic\/","title":"Auto Ran Star Tropic (fresh)","artistName":"Piano \u0026 Elektron","albumTitle":"microSong Entries","playbackUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/stream\/?fresh=1"}'></div>
          <span class="duration">00:15</span>
          <a rel="license" href="https://creativecommons.org/publicdomain/zero/1.0/">CC0</a>
        </body></html>
    """.trimIndent()
    private val scottSearchJson = """
        [{"id":6057,"link":"https://www.scottbuckley.com.au/library/in-this-moment/","title":{"rendered":"In This Moment"},"content":{"rendered":"<p>A bittersweet meditation for intimate solo piano.</p><p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment.mp3\">MP3</a></p><p><a href=\"http://creativecommons.org/licenses/by/4.0/\" rel=\"license\">CC BY 4.0</a></p>"}}]
    """.trimIndent()
    private val scottPostJson = """
        {"id":6057,"link":"https://www.scottbuckley.com.au/library/in-this-moment/","title":{"rendered":"In This Moment (fresh)"},"content":{"rendered":"<p>Refreshed.</p><p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment-fresh.mp3\">MP3</a></p><p><a href=\"https://creativecommons.org/licenses/by/4.0/\">CC BY 4.0</a></p>"}}
    """.trimIndent()
    private val ogaSearchHtml = """
        <div class="views-row"><a href="/content/faq">FAQ</a></div>
        <div class="views-row"><a href="/content/emotional-piano-loop">Emotional piano loop</a></div>
    """.trimIndent()
    private val ogaDetailHtml = """
        <html><head>
          <meta name="dcterms.title" content="Emotional piano loop">
          <meta name="dcterms.creator" content="extenz">
        </head><body>
          <div class="field-name-field-art-licenses">
            <a href="http://creativecommons.org/publicdomain/zero/1.0/">CC0</a>
            <span class='license-name'>CC0</span>
          </div>
          <audio><source src="https://opengameart.org/sites/default/files/styles/audio_with_background/public/audio_preview/untitled.mp3"></audio>
          <audio><source src="https://opengameart.org/sites/default/files/audio_preview/untitled.mp3.ogg"></audio>
          <a href="https://opengameart.org/sites/default/files/untitled.mp3?fresh=1">Download</a>
        </body></html>
    """.trimIndent()
    private val itunesSearch = """
        {"resultCount":1,"results":[{"kind":"song","trackId":1441626752,"trackName":"屋頂","artistName":"Landy Wen & Jay Chou","collectionName":"有點野","trackTimeMillis":225000,"previewUrl":"https://audio-ssl.itunes.apple.com/preview.m4a","trackViewUrl":"https://music.apple.com/us/album/1441626579?i=1441626752","artworkUrl100":"https://is1.mzstatic.com/100x100bb.jpg"}]}
    """.trimIndent()
    private val itunesLookup = """
        {"resultCount":1,"results":[{"kind":"song","trackId":1441626752,"trackName":"屋頂","artistName":"Landy Wen & Jay Chou","collectionName":"有點野","trackTimeMillis":225000,"previewUrl":"https://audio-ssl.itunes.apple.com/preview.m4a?fresh=1","trackViewUrl":"https://music.apple.com/us/album/1441626579?i=1441626752","artworkUrl100":"https://is1.mzstatic.com/100x100bb.jpg"}]}
    """.trimIndent()

    private fun MockRequestHandleScope.json(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.html(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))

    private fun repository(requests: MutableList<String>, failFma: Boolean = false): Pair<KotlinProviderRepository, HttpClient> {
        // K6.28：MockEngine handler 可能在不同线程并发执行，请求日志必须加锁，避免 ArrayList 并发写入丢元素造成偶发假失败。
        val requestLogLock = Mutex()
        val raw = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requestLogLock.withLock { requests += url }
                when {
                    url.startsWith("https://freemusicarchive.org/search") ->
                        if (failFma) respond("boom", HttpStatusCode.InternalServerError) else html(fmaSearchHtml)
                    url.startsWith("https://freemusicarchive.org/music/") -> html(fmaDetailHtml)
                    url.startsWith("https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts?search") -> json(scottSearchJson)
                    url.startsWith("https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts/6057") -> json(scottPostJson)
                    url.startsWith("https://opengameart.org/art-search") -> html(ogaSearchHtml)
                    url.startsWith("https://opengameart.org/content/emotional-piano-loop") -> html(ogaDetailHtml)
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
    fun fmaSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("changqing-fma"))
            val track = repo.searchAll("piano", null).tracks.single()
            assertEquals("changqing-fma:114849", track.id)
            assertEquals("changqing-fma", track.source)
            assertTrue(track.providerName?.contains("Free Music Archive") == true)
            assertTrue(track.providerTags.contains("source-identity:fma"))

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(
                requests.any { it.startsWith("https://freemusicarchive.org/music/Piano__Elektron/") },
                "播放前必须重新取 FMA 曲目页",
            )
            assertEquals("https://freemusicarchive.org/track/Auto_Ran_Star_Tropic/stream/?fresh=1", payload.url)
            assertEquals("Auto Ran Star Tropic (fresh)", payload.title)
            assertEquals("changqing-fma", payload.source)
            assertEquals("长青替代 · Free Music Archive 开放曲库", payload.providerName)
        } finally {
            client.close()
        }
    }

    @Test
    fun scottBuckleySearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("nianxin-scottbuckley"))
            val track = repo.searchAll("piano", null).tracks.single()
            assertEquals("nianxin-scottbuckley:6057", track.id)
            assertEquals("nianxin-scottbuckley", track.source)
            assertTrue(track.providerTags.contains("full-track"))
            assertTrue(track.providerTags.contains("cc:BY"))

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(requests.any { it.contains("/posts/6057?") }, "播放前必须按文章 id 重取详情")
            assertEquals(
                "https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment-fresh.mp3",
                payload.url,
            )
            assertEquals("In This Moment (fresh)", payload.title)
            assertEquals("nianxin-scottbuckley", payload.source)
        } finally {
            client.close()
        }
    }

    @Test
    fun openGameArtSearchResolveFlowsThroughProductionRepository() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("qdy-opengameart"))
            val track = repo.searchAll("piano", null).tracks.single()
            assertEquals("qdy-opengameart:emotional-piano-loop", track.id)
            assertEquals("qdy-opengameart", track.source)
            assertTrue(track.providerTags.contains("source-identity:opengameart"))

            val payload = repo.resolveTrack(track)
            assertNotNull(payload)
            assertTrue(
                requests.any { it == "https://opengameart.org/content/emotional-piano-loop" },
                "播放前必须重新取 OpenGameArt 作品页",
            )
            assertEquals("https://opengameart.org/sites/default/files/untitled.mp3?fresh=1", payload.url)
            assertFalse(payload.url.contains("audio_preview"))
            assertEquals("extenz", payload.artists)
            assertEquals("qdy-opengameart", payload.source)
        } finally {
            client.close()
        }
    }

    @Test
    fun singleProviderFailureDoesNotHideOtherProviderResults() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests, failFma = true)
        try {
            repo.updateEnabledProviders(setOf("changqing-fma", "qdy-opengameart"))
            val result = repo.searchAll("piano", null)
            assertEquals(1, result.tracks.size, "FMA 500 不得吞掉 OpenGameArt 结果")
            assertEquals("qdy-opengameart:emotional-piano-loop", result.tracks.single().id)
            assertNotNull(result.failure)
            assertEquals("changqing-fma", result.failure?.providerId)
            assertEquals(ProviderFailureKind.UpstreamContractChanged, result.failure?.kind)
        } finally {
            client.close()
        }
    }

    @Test
    fun unknownDownloadPermissionIsNeverTreatedAsDownloadable() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            val tracks = mutableListOf<MusicTrack>()
            listOf("changqing-fma", "nianxin-scottbuckley", "qdy-opengameart").forEach { providerId ->
                repo.updateEnabledProviders(setOf(providerId))
                tracks += repo.searchAll("piano", null).tracks
            }
            assertEquals(3, tracks.size)
            tracks.forEach { track ->
                val license = assertNotNull(track.license, "${track.id} 必须有结构化许可")
                assertFalse(license.downloadLicense, "${track.id} 不得把未知下载许可标成可下载")
                assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
                assertTrue(license.playLicense, "${track.id} 在线播放仍可用")
                assertFalse(canDownloadTrack(track), "${track.id} 下载门禁必须拒绝")
                val decision = evaluateDownloadPermission(track)
                assertFalse(decision.allowed)
                assertEquals(DownloadPermissionStatus.UNKNOWN, decision.status)
                assertTrue(!decision.reason.isNullOrBlank(), "必须给出拒绝原因供 UI 展示")
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun fullTrackAndPreviewKeepDistinctIdentityWhenBothEnabled() = runTest {
        val requests = mutableListOf<String>()
        val (repo, client) = repository(requests)
        try {
            repo.updateEnabledProviders(setOf("nianxin-scottbuckley", "nianxin-preview"))
            val tracks = repo.searchAll("piano", null).tracks
            assertEquals(2, tracks.size, "完整曲目与试听是两个独立来源，不得互相覆盖")
            val full = tracks.single { it.source == "nianxin-scottbuckley" }
            val preview = tracks.single { it.source == "nianxin-preview" }
            assertTrue(full.providerTags.contains("full-track"))
            assertFalse(full.providerTags.contains("preview-only"))
            assertTrue(preview.providerTags.contains("preview-only"))
            assertEquals(30_000L, preview.durationMs)
            assertEquals(DownloadPermissionStatus.DENIED, preview.license?.downloadPermissionStatus)
            assertTrue(full.providerName != preview.providerName)
        } finally {
            client.close()
        }
    }
}
