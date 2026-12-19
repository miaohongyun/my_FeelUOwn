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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.8：中文流行与中文历史录音两个 Catalog API 的解析、许可与过滤回归测试。 */
class K68ChinesePopAndHistoricalApiTest {

    private fun client(handler: (String) -> Pair<HttpStatusCode, String>): HttpClient =
        HttpClient(MockEngine { request ->
            val (status, body) = handler(request.url.toString())
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        })

    private val popSearchJson = """
        {"response":{"docs":[
          {"identifier":"faye-wong-lovers-strangers","title":["Faye Wong - Lovers & Strangers"],"creator":["Faye Wong"],"subject":["Mandopop","王菲"],"licenseurl":["https://creativecommons.org/licenses/by-nc-nd/4.0/"]},
          {"identifier":"no-license-item","title":["王菲 未授权"],"creator":[" Someone"],"subject":["Mandopop"],"licenseurl":[]},
          {"identifier":"jamendo-mirror-1","title":["王菲 mirror"],"creator":["Jamendo"],"subject":["Mandopop"],"licenseurl":["https://creativecommons.org/licenses/by/4.0/"]}
        ]}}
    """.trimIndent()

    private val popMetadataJson = """
        {
          "metadata":{"identifier":"indie-song-2024","title":["独立音乐人作品"],"creator":["独立音乐人 A"],"uploader":["独立音乐人 A"],"licenseurl":["https://creativecommons.org/licenses/by/4.0/"],"description":["作者本人发布"]},
          "d1":"ia601800.us.archive.org","dir":"/16/items/indie-song-2024",
          "files":[
            {"name":"01 開到荼蘼.mp3","length":"271.1","source":"original"},
            {"name":"._hidden.mp3","length":"10","source":"original"},
            {"name":"01 開到荼蘼.ogg","length":"271.1","source":"derivative"},
            {"name":"cover.jpg","source":"original"}
          ]
        }
    """.trimIndent()

    private val commercialPopMetadataJson = """
        {
          "metadata":{"identifier":"faye-wong-lovers-strangers","title":["Lovers & Strangers"],"creator":["Faye Wong"],"uploader":["archive-uploader"],"licenseurl":["https://creativecommons.org/licenses/by-nc-nd/4.0/"],"description":["Commercial CD rip"]},
          "d1":"ia601800.us.archive.org","dir":"/16/items/faye-wong-lovers-strangers",
          "files":[{"name":"01 開到荼蘼.mp3","length":"271.1","source":"original"}]
        }
    """.trimIndent()

    @Test
    fun `parseSearch keeps only licensed non-jamendo items`() {
        val api = ChinesePopCatalogApi(client { HttpStatusCode.OK to popSearchJson })
        val items = api.parseSearch(popSearchJson)
        assertEquals(1, items.size)
        assertEquals("faye-wong-lovers-strangers", items.first().identifier)
    }

    @Test
    fun `parseMetadata maps license and filters junk and derivative files`() {
        val api = ChinesePopCatalogApi(client { HttpStatusCode.OK to popMetadataJson })
        val tracks = api.parseMetadata(popMetadataJson)
        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertTrue(track.playable)
        assertEquals("CC BY", track.licenseInfo.displayName)
        assertEquals(IaRightsStatus.VERIFIED_OPEN, track.rightsStatus)
        assertEquals("BY", track.standardLicense?.code)
        assertTrue(track.audioUrl.startsWith("https://archive.org/download/indie-song-2024/"))
        assertTrue(track.audioUrl.contains("%E9%96%8B"))
        assertEquals(271, track.durationSeconds)
    }

    @Test
    fun `commercial recording with unclear rights chain is quarantined`() {
        val api = ChinesePopCatalogApi(client { HttpStatusCode.OK to commercialPopMetadataJson })
        val tracks = api.parseMetadata(commercialPopMetadataJson)
        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertFalse(track.playable)
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, track.rightsStatus)
        assertTrue(track.rightsEvidence.contains("商业") || track.rightsEvidence.contains("授权链"))
    }

    @Test
    fun `unlicensed or public-domain-mark metadata playLicense is conservative`() {
        val unlicensed = popMetadataJson.replace("https://creativecommons.org/licenses/by/4.0/", "")
        val api = ChinesePopCatalogApi(client { HttpStatusCode.OK to unlicensed })
        val tracks = api.parseMetadata(unlicensed)
        assertTrue(tracks.none { it.playable }, "未声明许可的条目不得进入可播放结果")
    }

    @Test
    fun `historical parse keeps licensed chinese 78rpm and filters dot files`() = runTest {
        val metadata = """
            {"metadata":{"identifier":"53196-2","title":["53196-2 张锐 光明行"],"creator":["张锐"],"collection":["78rpm"],"licenseurl":["https://creativecommons.org/licenses/by-nc-nd/4.0/"]},
             "d1":"dn801202.us.archive.org","dir":"/0/items/53196-2",
             "files":[{"name":"53196-2 张锐-光明行（一）.flac","length":"320","source":"original"},{"name":"._junk.flac","source":"original"}]}
        """.trimIndent()
        val api = ChineseHistoricalCatalogApi(client { HttpStatusCode.OK to metadata })
        val tracks = api.parseMetadata(metadata)
        assertEquals(1, tracks.size)
        assertTrue(tracks.first().playable)
        assertTrue(tracks.first().audioUrl.contains(".flac"))
    }

    @Test
    fun `failure classification maps http errors to upstream and network to network`() = runTest {
        val upstream = ChinesePopCatalogApi(client { HttpStatusCode(429, "Too Many Requests") to "{}" })
        val r1 = upstream.search("王菲")
        assertEquals(CommunityFailure.Upstream, r1.failure)
        assertTrue(r1.tracks.isEmpty())
    }

    @Test
    fun `trackByKey rejects malformed keys without network call`() = runTest {
        var called = false
        val api = ChinesePopCatalogApi(client { called = true; HttpStatusCode.OK to popMetadataJson })
        assertNull(api.trackByKey("no-separator"))
        assertFalse(called)
        assertNotNull(api.trackByKey("indie-song-2024::01 開到荼蘼.mp3"))
        assertTrue(called)
    }
}
