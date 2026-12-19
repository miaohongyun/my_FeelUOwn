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

/** K6.7：中文来源解析器离线测试，夹具取自公开接口结构但不发真实网络请求。 */
class K67ChineseCatalogApiTest {

    private val noopClient = HttpClient(MockEngine { error("解析测试不应发请求") })

    private val iaSearchJson = """
        {"response":{"docs":[
          {"identifier":"chinese-instrumental-music","title":"Chinese Instrumental Music","creator":"cl0udn0te","subject":["Chinese","instrumentals","music"],"licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"},
          {"identifier":"unknown-license","title":"No license","creator":"someone","subject":["Chinese"],"licenseurl":""}
        ]}}
    """.trimIndent()

    private val iaMetadataJson = """
        {"d1":"ia600909.us.archive.org","d2":"ia800909.us.archive.org","dir":"/31/items/chinese-instrumental-music",
         "metadata":{"identifier":"chinese-instrumental-music","title":"Chinese Instrumental Music","creator":"cl0udn0te","uploader":"cl0udn0te","description":"作者本人发布","licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"},
         "files":[
           {"name":"celestial-bamboo-melody-297315.mp3","format":"VBR MP3","size":"4551168","length":"142.22","source":"original"},
           {"name":"preview.mp3","source":"derivative"},
           {"name":"cover.jpg","source":"original"}
         ]}
    """.trimIndent()

    @Test
    fun chineseQueryExpansionKeepsOriginalAndAddsAuditableAliases() {
        assertEquals("中文", ChineseQuerySupport.expand("中文").first())
        assertTrue("Chinese" in ChineseQuerySupport.expand("中文"))
        assertTrue("Mandarin" in ChineseQuerySupport.expand("普通话"))
        assertTrue(ChineseQuerySupport.hasCjk("大香山 = Ta hsiang shan"))
        assertTrue(!ChineseQuerySupport.hasCjk("celestial bamboo melody"))
        assertTrue(ChineseQuerySupport.relevanceScore("中文", "中文歌曲", "歌手") > 0)
    }

    @Test
    fun internetArchiveParsesOnlyLicensedOriginalAudioFiles() {
        val api = InternetArchiveCatalogApi(noopClient)
        val items = api.parseSearch(iaSearchJson)
        assertEquals(1, items.size, "无许可条目必须被过滤")
        assertEquals("chinese-instrumental-music", items.single().identifier)

        val tracks = api.parseMetadata(iaMetadataJson)
        assertEquals(1, tracks.size, "派生预览与非音频文件必须被过滤")
        val track = tracks.single()
        assertEquals("chinese-instrumental-music::celestial-bamboo-melody-297315.mp3", track.id)
        assertEquals("celestial bamboo melody 297315", track.name)
        assertEquals("cl0udn0te", track.artist)
        assertEquals(142, track.durationSeconds)
        assertEquals(
            "https://archive.org/download/chinese-instrumental-music/celestial-bamboo-melody-297315.mp3",
            track.audioUrl,
        )
        assertEquals("CC0", track.standardLicense?.code)
        assertEquals(IaRightsStatus.VERIFIED_OPEN, track.rightsStatus)
        assertEquals(IaRightsBasis.CC0_DEDICATION, track.rightsBasis)
    }

    @Test
    fun internetArchiveUsesOfficialDownloadUrlAndRejectsUnsafeStorageHost() {
        val api = InternetArchiveCatalogApi(noopClient)
        // K6.10：音频地址使用官方永久下载路径，不再依赖 d1/d2/server 拼接。
        val withoutStorageFields = """
            {"metadata":{"identifier":"chinese-instrumental-music","title":"Chinese Instrumental Music","creator":"cl0udn0te","uploader":"cl0udn0te","description":"作者本人发布","licenseurl":"https://creativecommons.org/publicdomain/zero/1.0/"},
             "files":[{"name":"track.mp3","length":"100","source":"original"}]}
        """.trimIndent()
        val parsed = api.parseMetadata(withoutStorageFields)
        assertEquals(1, parsed.size)
        assertEquals(
            "https://archive.org/download/chinese-instrumental-music/track.mp3",
            parsed.single().audioUrl,
        )
        // 若上游提供了非白名单存储主机，必须拒绝而不是使用。
        val evilHost = withoutStorageFields.replace("{", "{\"d1\":\"evil.example\",")
        assertTrue(api.parseMetadata(evilHost).isEmpty(), "非 Internet Archive 白名单存储主机必须拒绝")
    }

    @Test
    fun internetArchiveSearchUsesExplicitLicenseAndChineseTerms() = runTest {
        val requests = mutableListOf<String>()
        val client = HttpClient(
            MockEngine { request ->
                requests += request.url.toString()
                val body = if (request.url.toString().contains("advancedsearch.php")) iaSearchJson else iaMetadataJson
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val result = InternetArchiveCatalogApi(client).search("中文")
        assertTrue(result.tracks.isNotEmpty())
        assertTrue(requests.first().contains("advancedsearch.php"))
        assertTrue(requests.first().contains("licenseurl%3A%2A"), "查询必须限制为有许可条目")
        assertTrue(requests.any { it.contains("/metadata/chinese-instrumental-music") })
    }

    @Test
    fun wikimediaCommonsParsesAudioAndIgnoresImages() {
        val json = """
            {"query":{"pages":{
              "94087451":{"pageid":94087451,"title":"File:大香山.mp3","imageinfo":[{"mime":"audio/mpeg","duration":178.95,"url":"https://upload.wikimedia.org/wikipedia/commons/d/d8/example.mp3","descriptionurl":"https://commons.wikimedia.org/wiki/File:%E5%A4%A7%E9%A6%99%E5%B1%B1.mp3","extmetadata":{"LicenseShortName":{"value":"Public domain"},"LicenseUrl":{"value":""},"Artist":{"value":"Unidentified &lt;group&gt;"}}}]},
              "999":{"pageid":999,"title":"File:cover.jpg","imageinfo":[{"mime":"image/jpeg","url":"https://upload.wikimedia.org/x.jpg"}]},
              "1000":{"title":"File:missing.mp3","missing":""}
            }}}
        """.trimIndent()
        val tracks = WikimediaCommonsCatalogApi(noopClient).parseImageInfo(json)
        assertEquals(1, tracks.size)
        val track = tracks.single()
        assertEquals("94087451", track.pageId)
        assertEquals("Unidentified <group>", track.artist)
        assertEquals("Public domain", track.licenseName)
        assertTrue(track.isPublicDomain)
        assertNull(track.standardLicense)
        assertEquals(178, track.durationSeconds)
    }

    @Test
    fun openverseParsesLicenseAndKeepsAggregatorIdentity() {
        val json = """
            {"result_count":1,"results":[{"id":"abc123","title":"中文开放音频","creator":"Test Creator","license":"by","license_url":"https://creativecommons.org/licenses/by/4.0/","url":"https://upload.wikimedia.org/example.ogg","foreign_landing_url":"https://commons.wikimedia.org/wiki/File:example.ogg","source":"wikimedia_audio","duration":120000}]}
        """.trimIndent()
        val api = OpenverseAudioCatalogApi(noopClient)
        val tracks = api.parseSearch(json)
        assertEquals(1, tracks.size)
        val track = tracks.single()
        assertEquals("BY", track.standardLicense?.code)
        assertEquals("wikimedia_audio", track.source)
        assertEquals(120, track.durationSeconds)
        assertNotNull(api.parseTrack("""{"id":"abc123","title":"中文开放音频","creator":"Test","license":"cc0","url":"https://example.org/a.mp3"}"""))
    }
}
