package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.6：FMA / Scott Buckley / OpenGameArt 三个公开来源的解析器测试。
 *
 * 夹具取自真实公开页面结构（`data-track-info` JSON、WordPress REST 文章正文、
 * OpenGameArt 搜索与作品页），但全部通过 MockEngine 离线验证，不代表真实网络。
 */
class K66CommunityCatalogApiTest {

    private val noopClient = HttpClient(MockEngine { error("解析测试不应发请求") })

    // ---- HTML 实体与标签工具 ----

    @Test
    fun htmlEntitiesAndTagsAreDecodedWithoutTouchingUnknownEntities() {
        assertEquals("Piano & Elektron", decodeHtmlEntities("Piano &amp; Elektron"))
        assertEquals("It's “fine” — ok", decodeHtmlEntities("It&#039;s &#8220;fine&#8221; &#8212; ok"))
        assertEquals("&#x27;", decodeHtmlEntities("&#x27;"), "未知十六进制实体原样保留")
        assertEquals("A & B C", stripHtmlTags("<p>A &amp; B</p>\n  <b>C</b>"))
        assertEquals("", stripHtmlTags("   <br/>  "))
    }

    // ---- Free Music Archive ----

    private val fmaSearchHtml = """
        <div class="views-row">
          <div data-track-info='{"id":"114849","handle":"Auto_Ran_Star_Tropic","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/2015021275957958\/Auto_Ran_Star_Tropic\/","title":"Auto Ran Star Tropic","artistName":"Piano \u0026 Elektron","albumTitle":"microSong Entries","playbackUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/stream\/","downloadUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/download\/"}'></div>
          <span class="inline-flex items-center">00:15</span>
        </div>
        <div class="views-row">
          <div data-track-info='{"id":"999","handle":"Bad","url":"https:\/\/evil.example\/track\/bad","title":"Bad Host","playbackUrl":"https:\/\/evil.example\/stream\/"}'></div>
          <span>00:20</span>
        </div>
        <div class="views-row">
          <div data-track-info='{"id":"1000","handle":"NoAudio","url":"https:\/\/freemusicarchive.org\/music\/NoAudio\/","title":"No Audio"}'></div>
        </div>
    """.trimIndent()

    private val fmaTrackHtml = """
        <html>
          <head><link rel="license" href="https://creativecommons.org/publicdomain/zero/1.0/"></head>
          <body>
            <div data-track-info='{"id":"114849","handle":"Auto_Ran_Star_Tropic","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/2015021275957958\/Auto_Ran_Star_Tropic\/","title":"Auto Ran Star Tropic","artistName":"Piano \u0026 Elektron","albumTitle":"microSong Entries","playbackUrl":"https:\/\/freemusicarchive.org\/track\/Auto_Ran_Star_Tropic\/stream\/"}'></div>
            <span class="duration">00:15</span>
          </body>
        </html>
    """.trimIndent()

    @Test
    fun fmaSearchParsesEmbeddedTrackInfoAndDropsUntrustedEntries() {
        val api = FmaCatalogApi(noopClient)
        val tracks = api.parseSearch(fmaSearchHtml)
        assertEquals(1, tracks.size, "外部主机与缺少音频地址的条目必须被过滤")
        val track = tracks.single()
        assertEquals("114849", track.id)
        assertEquals("Auto Ran Star Tropic", track.name)
        assertEquals("Piano & Elektron", track.artist)
        assertEquals("microSong Entries", track.album)
        assertEquals(15, track.durationSeconds)
        assertEquals("https://freemusicarchive.org/track/Auto_Ran_Star_Tropic/stream/", track.audioUrl)
        assertEquals(
            "https://freemusicarchive.org/music/Piano__Elektron/2015021275957958/Auto_Ran_Star_Tropic/",
            track.pageUrl,
        )
        assertNull(track.licenseUrl, "搜索页不提供逐曲许可")
        assertNull(track.standardLicense)
    }

    @Test
    fun fmaTrackPageParsesCcLicenseAndKeepsStreamUrl() {
        val api = FmaCatalogApi(noopClient)
        val track = api.parseTrackPage(fmaTrackHtml)
        assertNotNull(track)
        assertEquals("114849", track.id)
        assertEquals("https://creativecommons.org/publicdomain/zero/1.0/", track.licenseUrl)
        assertEquals("CC0", track.licenseName)
        assertEquals("CC0", track.standardLicense?.code)
    }

    @Test
    fun fmaSearchAndTrackPageUseExpectedUrlsAndRejectUntrustedPageUrl() = runTest {
        var requested = ""
        val client = HttpClient(
            MockEngine { request ->
                requested = request.url.toString()
                respond(fmaSearchHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            },
        )
        val api = FmaCatalogApi(client)
        val result = api.search("piano")
        assertTrue(result.tracks.isNotEmpty())
        assertTrue(requested.startsWith("https://freemusicarchive.org/search?quicksearch=piano"))

        val before = requested
        assertNull(api.trackByPageUrl("https://evil.example/music/x"), "非 FMA 主机必须拒绝")
        assertNull(api.trackByPageUrl("https://freemusicarchive.org/search?x=1"), "非曲目路径必须拒绝")
        assertNull(api.trackByPageUrl("https://freemusicarchive.org/music/a b"), "含空白必须拒绝")
        assertEquals(before, requested, "被拒绝的 URL 不得发请求")
    }

    // ---- Scott Buckley ----

    private val scottPostsJson = """
        [
          {
            "id": 6057,
            "link": "https://www.scottbuckley.com.au/library/in-this-moment/",
            "title": { "rendered": "In This Moment" },
            "content": { "rendered": "<p>A bittersweet meditation for intimate solo piano.</p>\n<p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment.mp3\" download=\"InThisMoment.mp3\">MP3 (Full Mix)</a></p>\n<p><a href=\"http://creativecommons.org/licenses/by/4.0/\" rel=\"license\">CC BY 4.0</a></p>" }
          },
          {
            "id": 7000,
            "link": "https://www.scottbuckley.com.au/library/evil-audio/",
            "title": { "rendered": "Evil Audio" },
            "content": { "rendered": "<p><a href=\"https://evil.example/song.mp3\">MP3</a></p>" }
          },
          {
            "id": 7001,
            "link": "https://evil.example/library/post/",
            "title": { "rendered": "Bad Link" },
            "content": { "rendered": "<p><a href=\"https://www.scottbuckley.com.au/a.mp3\">MP3</a></p>" }
          }
        ]
    """.trimIndent()

    private val scottPostJson = """
        {
          "id": 6057,
          "link": "https://www.scottbuckley.com.au/library/in-this-moment/",
          "title": { "rendered": "In This Moment" },
          "content": { "rendered": "<p>Refreshed.</p><p><a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment-fresh.mp3\">MP3</a></p><p><a href=\"https://creativecommons.org/licenses/by/4.0/\">CC BY 4.0</a></p>" }
        }
    """.trimIndent()

    @Test
    fun scottBuckleyParsesPostsAndEnforcesOwnHostForAudioAndPage() {
        val api = ScottBuckleyCatalogApi(noopClient)
        val tracks = api.parseSearch(scottPostsJson)
        assertEquals(1, tracks.size, "外部音频主机或非官方文章链接必须被过滤")
        val track = tracks.single()
        assertEquals("6057", track.id)
        assertEquals("In This Moment", track.name)
        assertEquals("Scott Buckley", track.artist)
        assertEquals(
            "https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment.mp3",
            track.audioUrl,
        )
        assertEquals("https://www.scottbuckley.com.au/library/in-this-moment/", track.pageUrl)
        assertEquals("https://creativecommons.org/licenses/by/4.0", track.licenseUrl)
        assertEquals("CC BY", track.licenseName)
        assertEquals("BY", track.standardLicense?.code)
        assertTrue(track.description.startsWith("A bittersweet meditation"), "描述必须转纯文本")
        assertTrue(track.description.length <= 240)
    }

    @Test
    fun scottBuckleyParsesSinglePostAndUsesExpectedEndpoints() = runTest {
        val requests = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requests += url
                if (url.contains("/posts/6057")) {
                    respond(scottPostJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(scottPostsJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )
        val api = ScottBuckleyCatalogApi(client)
        val searched = api.search("piano", limit = 5)
        assertEquals(1, searched.tracks.size)
        assertTrue(
            requests.first().startsWith("https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts?search=piano"),
        )
        assertTrue(requests.first().contains("per_page=5"))

        val fresh = api.trackById("6057")
        assertNotNull(fresh)
        assertEquals(
            "https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment-fresh.mp3",
            fresh.audioUrl,
        )
        assertTrue(requests.last().contains("/posts/6057?"))
        assertTrue(requests.last().contains("_fields="))

        val count = requests.size
        assertNull(api.trackById("../etc/passwd"), "非数字 id 必须拒绝")
        assertEquals(count, requests.size, "被拒绝的 id 不得发请求")
    }

    @Test
    fun scottBuckleyPostWithoutLicenseKeepsLicenseNull() {
        val api = ScottBuckleyCatalogApi(noopClient)
        val raw = """
            {"id": 1, "link": "https://www.scottbuckley.com.au/library/x/", "title": {"rendered": "No License"},
             "content": {"rendered": "<a href=\"https://www.scottbuckley.com.au/x.mp3\">MP3</a>"}}
        """.trimIndent()
        val track = api.parsePost(raw)
        assertNotNull(track)
        assertNull(track.licenseUrl)
        assertNull(track.standardLicense)
    }

    // ---- OpenGameArt ----

    private val ogaSearchHtml = """
        <div class="views-row"><a href="/content/faq" title="Frequently Asked Questions">FAQ</a></div>
        <div class="views-row"><a href="/content/jrpg2-piano">JRPG2 Piano</a></div>
        <div class="views-row"><a href="/content/emotional-piano-loop">Emotional piano loop</a></div>
        <div class="views-row"><a href="/content/emotional-piano-loop">Duplicate entry</a></div>
        <div class="views-row"><a href="/content/bad slug">Bad slug</a></div>
    """.trimIndent()

    private val ogaDetailHtml = """
        <html>
          <head>
            <meta name="dcterms.title" content="Emotional piano loop">
            <meta name="dcterms.creator" content="extenz">
          </head>
          <body>
            <div class="field-name-field-art-licenses">
              <a href="http://creativecommons.org/publicdomain/zero/1.0/">CC0</a>
              <span class='license-name'>CC0</span>
            </div>
            <audio><source src="https://opengameart.org/sites/default/files/styles/audio_with_background/public/audio_preview/untitled.mp3"></audio>
            <audio><source src="https://opengameart.org/sites/default/files/audio_preview/untitled.mp3.ogg"></audio>
            <a href="https://opengameart.org/sites/default/files/untitled.mp3">Download</a>
          </body>
        </html>
    """.trimIndent()

    @Test
    fun openGameArtSearchSkipsFaqDuplicatesAndInvalidSlugs() {
        val api = OpenGameArtCatalogApi(noopClient)
        val items = api.parseSearch(ogaSearchHtml)
        assertEquals(listOf("jrpg2-piano", "emotional-piano-loop"), items.map { it.slug })
        assertEquals("Emotional piano loop", items.last().name)
        assertEquals("https://opengameart.org/content/emotional-piano-loop", items.last().pageUrl)
    }

    @Test
    fun openGameArtDetailExtractsAuthorLicenseAndSkipsPreviewAudio() {
        val api = OpenGameArtCatalogApi(noopClient)
        val track = api.parseDetail(ogaDetailHtml, "emotional-piano-loop")
        assertNotNull(track)
        assertEquals("Emotional piano loop", track.name)
        assertEquals("extenz", track.author)
        assertEquals("https://opengameart.org/sites/default/files/untitled.mp3", track.audioUrl)
        assertEquals("https://creativecommons.org/publicdomain/zero/1.0/", track.licenseUrl)
        assertEquals("CC0", track.licenseName)
        assertEquals("CC0", track.standardLicense?.code)
        assertEquals("https://opengameart.org/content/emotional-piano-loop", track.pageUrl)
    }

    @Test
    fun openGameArtDetailFallsBackToOggAndRejectsMissingAudioOrTitle() {
        val api = OpenGameArtCatalogApi(noopClient)
        val oggOnly = """
            <meta name="dcterms.title" content="Ogg Track">
            <a href="https://opengameart.org/sites/default/files/song.ogg">full</a>
        """.trimIndent()
        val track = api.parseDetail(oggOnly, "ogg-track")
        assertNotNull(track)
        assertEquals("https://opengameart.org/sites/default/files/song.ogg", track.audioUrl)
        assertEquals("OpenGameArt 作者", track.author, "缺少作者时必须使用明确占位，不伪造作者")
        assertNull(track.licenseUrl)

        val noAudio = """<meta name="dcterms.title" content="No Audio">""".trimIndent()
        assertNull(api.parseDetail(noAudio, "no-audio"))
        val noTitle = """<a href="https://opengameart.org/sites/default/files/a.mp3">x</a>""".trimIndent()
        assertNull(api.parseDetail(noTitle, "no-title"))
    }

    @Test
    fun openGameArtSearchAndDetailUseExpectedUrlsAndValidateSlug() = runTest {
        val requests = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                val url = request.url.toString()
                requests += url
                if (url.contains("/content/")) {
                    respond(ogaDetailHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                } else {
                    respond(ogaSearchHtml, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                }
            },
        )
        val api = OpenGameArtCatalogApi(client)
        val result = api.search("piano", limit = 1)
        assertEquals(1, result.tracks.size)
        assertTrue(requests.first().startsWith("https://opengameart.org/art-search?keys=piano"))

        val detail = api.trackBySlug("emotional-piano-loop")
        assertNotNull(detail)
        assertEquals("https://opengameart.org/content/emotional-piano-loop", requests.last())

        val count = requests.size
        assertNull(api.trackBySlug("../secret"), "非法 slug 必须拒绝")
        assertEquals(count, requests.size, "被拒绝的 slug 不得发请求")
    }

    @Test
    fun catalogApisClassifyFailures() = runTest {
        val failing = HttpClient(MockEngine { respond("boom", HttpStatusCode.InternalServerError) })
        val network = HttpClient(MockEngine { throw RuntimeException("down") })
        assertEquals(CommunityFailure.Upstream, FmaCatalogApi(failing).search("piano").failure)
        assertEquals(CommunityFailure.Network, FmaCatalogApi(network).search("piano").failure)
        assertEquals(CommunityFailure.Upstream, ScottBuckleyCatalogApi(failing).search("piano").failure)
        assertEquals(CommunityFailure.Network, ScottBuckleyCatalogApi(network).search("piano").failure)
        assertEquals(CommunityFailure.Upstream, OpenGameArtCatalogApi(failing).search("piano").failure)
        assertEquals(CommunityFailure.Network, OpenGameArtCatalogApi(network).search("piano").failure)
    }

    @Test
    fun emptyKeywordsNeverCallNetwork() = runTest {
        val client = HttpClient(MockEngine { error("空关键词不得发请求") })
        assertTrue(FmaCatalogApi(client).search("  ").tracks.isEmpty())
        assertTrue(ScottBuckleyCatalogApi(client).search("").tracks.isEmpty())
        assertTrue(OpenGameArtCatalogApi(client).search("   ").tracks.isEmpty())
    }
}
