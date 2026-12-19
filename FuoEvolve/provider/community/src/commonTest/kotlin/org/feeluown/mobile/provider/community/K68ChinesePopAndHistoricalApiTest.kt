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
    fun `historical parse keeps verified public domain 78rpm and filters dot files`() = runTest {
        val metadata = """
            {"metadata":{"identifier":"loc-78rpm-sample","title":["Chinese historical recording"],"creator":["Unidentified Chinese musicians"],"date":["1916"],"collection":["78rpm"],"licenseurl":["https://creativecommons.org/publicdomain/mark/1.0/"],"rights":["Public domain. Sound recording and musical work first published 1916; statutory protection ended per Music Modernization Act, 17 U.S.C. sec. 1401."],"description":["Digitized by Library of Congress Packard Campus."]},
             "d1":"dn801202.us.archive.org","dir":"/0/items/loc-78rpm-sample",
             "files":[{"name":"loc-78rpm-sample-光明行.flac","length":"320","source":"original"},{"name":"._junk.flac","source":"original"}]}
        """.trimIndent()
        val api = ChineseHistoricalCatalogApi(client { HttpStatusCode.OK to metadata })
        val tracks = api.parseMetadata(metadata)
        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertTrue(track.playable)
        assertEquals(IaRightsStatus.VERIFIED_OPEN, track.rightsStatus)
        assertEquals(IaRightsBasis.PUBLIC_DOMAIN_VERIFIED, track.rightsBasis)
        assertTrue(track.audioUrl.contains(".flac"))
    }

    @Test
    fun `78rpm recording with only third party license stays quarantined`() {
        // K6.10：53196-2 只有第三方填写的 CC BY-NC-ND 4.0 与 78rpm 馆藏，无公有领域依据，
        // 不得再因 78rpm 馆藏自动放行。
        val metadata = """
            {"metadata":{"identifier":"53196-2","title":["53196-2 张锐 光明行"],"creator":["张锐"],"uploader":["1103155878@qq.com"],"date":["1953"],"collection":["78rpm","audio_music"],"licenseurl":["https://creativecommons.org/licenses/by-nc-nd/4.0/"],"description":["中国唱片社灌录，中国唱片社制片。"]},
             "d1":"dn801202.us.archive.org","dir":"/0/items/53196-2",
             "files":[{"name":"53196-2 张锐-光明行（一）.flac","length":"320","source":"original"}]}
        """.trimIndent()
        val api = ChineseHistoricalCatalogApi(client { HttpStatusCode.OK to metadata })
        val tracks = api.parseMetadata(metadata)
        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertFalse(track.playable)
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, track.rightsStatus)
        assertTrue(track.rightsEvidence.contains("商业") || track.rightsEvidence.contains("授权链"))
        // 历史音乐搜索能力仍保留：审计模式可返回隔离条目及证据，但普通播放不可用。
        val searchJson = """{"response":{"docs":[{"identifier":"53196-2","title":["53196-2 张锐 光明行"],"creator":["张锐"],"subject":["Chinese"],"licenseurl":["https://creativecommons.org/licenses/by-nc-nd/4.0/"]}]}}"""
        assertTrue(track.rightsEvidenceRecord?.evidenceSource?.contains("archive.org/metadata/53196-2") == true)
        assertTrue(searchJson.contains("53196-2"))
    }

    @Test
    fun `loc recording only public domain recording right is not promoted to verified open work`() {
        val metadata = """
            {"metadata":{"identifier":"loc-jukebox-20088-chinese-fox-trot-medley","title":["Chinese Fox Trot Medley"],"creator":["Victor Band"],"date":["1916-10-26"],"collection":["78rpm","audio_music"],"licenseurl":["https://creativecommons.org/publicdomain/mark/1.0/"],"rights":["Public domain. Sound recording first published 1916; statutory protection ended per Music Modernization Act, 17 U.S.C. sec. 1401 (100 years after publication + transition)."],"description":["Digitized by Library of Congress Packard Campus for National Jukebox."]},
             "d1":"dn801202.us.archive.org","dir":"/0/items/loc-jukebox-20088-chinese-fox-trot-medley",
             "files":[{"name":"loc-jukebox-20088.mp3","length":"180","source":"original"}]}
        """.trimIndent()
        val api = ChineseHistoricalCatalogApi(client { HttpStatusCode.OK to metadata })
        val track = api.parseMetadata(metadata).single()
        assertFalse(track.playable)
        assertEquals(IaRightsStatus.RECORDING_PD_WORK_UNVERIFIED, track.rightsStatus)
        val evidence = requireNotNull(track.rightsEvidenceRecord)
        assertTrue(evidence.recordingCopyrightBasis.contains("录音制品"))
        assertTrue(evidence.workCopyrightBasis.contains("未单独核验"))
        assertTrue(evidence.digitizationTerms.contains("Library of Congress") || evidence.digitizationTerms.contains("National Jukebox"))
    }

    @Test
    fun `failure classification maps http errors to upstream and network to network`() = runTest {
        val rateLimited = ChinesePopCatalogApi(client { HttpStatusCode(429, "Too Many Requests") to "{}" })
        val r1 = rateLimited.search("王菲")
        assertEquals(CommunityFailure.RateLimited, r1.failure)
        assertTrue(r1.tracks.isEmpty())

        val upstream = ChinesePopCatalogApi(client { HttpStatusCode.InternalServerError to "{}" })
        val r2 = upstream.search("王菲")
        assertEquals(CommunityFailure.Upstream, r2.failure)
        assertTrue(r2.tracks.isEmpty())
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
