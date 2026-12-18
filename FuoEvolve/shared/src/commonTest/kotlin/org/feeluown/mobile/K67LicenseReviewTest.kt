package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.provider.changqing.ChangqingIndependentProvider
import org.feeluown.mobile.provider.community.ChangqingFmaProvider
import org.feeluown.mobile.provider.community.FmaCatalogApi
import org.feeluown.mobile.provider.community.NianxinFullProvider
import org.feeluown.mobile.provider.community.OpenGameArtCatalogApi
import org.feeluown.mobile.provider.community.QdyOpenGameArtProvider
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.7：对 K6.5/K6.6 六个既有开放曲库来源做许可复核回归。
 *
 * 守的是统一底线：
 * - 曲目级 CC 许可只来自上游明确字段/链接，缺失时保持 UNKNOWN；
 * - 任何来源的作品许可都不能自动推导为项目下载授权，下载权限恒为 UNKNOWN 且被门禁拒绝；
 * - 搜索页未提供逐曲许可时，只允许在线播放并标记 `license-not-fetched`。
 * ccMixter 与 open.audio 的完整 CC 组合矩阵已由 CcLicenseMatrixTest 覆盖。
 */
class K67LicenseReviewTest {

    private fun credentials() = InMemoryProviderCredentialStore()

    private fun client(body: String, contentType: String): HttpClient = HttpClient(
        MockEngine { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, contentType)) },
    )

    @Test
    fun audiusLicenseStaysUnknownAndStreamableOnly() = runTest {
        val body = """
            {"data":[{"id":"a1","title":"中文测试","duration":180,"is_streamable":true,"is_available":true,"permalink":"/u/a1","license":null,"user":{"name":"测试歌手"}}]}
        """.trimIndent()
        val provider = ChangqingIndependentProvider(credentials(), client(body, "application/json"))
        val track = provider.search("中文").tracks.single()
        val license = assertNotNull(track.license)
        assertEquals("UNKNOWN", license.licenseType, "Audius license 为空时必须保持 UNKNOWN")
        assertEquals("audius-api:is_streamable", license.licenseSource)
        assertTrue(license.playLicense, "is_streamable 只代表可在线播放")
        assertFalse(license.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))
    }

    @Test
    fun fmaSearchLicenseUnknownAndTrackPageLicenseParsed() = runTest {
        val trackInfo = """
            <div data-track-info='{"id":"114849","url":"https:\/\/freemusicarchive.org\/music\/Piano__Elektron\/x\/","title":"中国电视 一","artistName":"Lao Ban","albumTitle":"NOISE","playbackUrl":"https:\/\/freemusicarchive.org\/track\/x\/stream\/"}'></div>
        """.trimIndent()
        val searchHtml = trackInfo
        val provider = ChangqingFmaProvider(credentials(), client(searchHtml, "text/html"))
        val track = provider.search("中国").tracks.single()
        val license = assertNotNull(track.license)
        assertEquals("UNKNOWN", license.licenseType, "FMA 搜索页不含逐曲许可")
        assertEquals("fma-search:license-not-fetched", license.licenseSource)
        assertTrue(license.playLicense)
        assertFalse(license.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))

        val pageHtml = trackInfo + """
            <a rel="license" href="https://creativecommons.org/licenses/by-nc-sa/4.0/">CC BY-NC-SA 4.0</a>
        """.trimIndent()
        val parsed = assertNotNull(
            FmaCatalogApi(HttpClient(MockEngine { error("不应发请求") })).parseTrackPage(pageHtml),
        )
        assertEquals("BY-NC-SA", parsed.standardLicense?.code)
        assertEquals("CC BY-NC-SA", parsed.licenseName)
    }

    @Test
    fun scottBuckleyLicenseComesFromPostContentAndMissingLicenseIsConservative() = runTest {
        val licensedBody = """
            [{"id":6057,"link":"https://www.scottbuckley.com.au/library/in-this-moment/","title":{"rendered":"In This Moment"},
              "content":{"rendered":"A piece. <a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/InThisMoment.mp3\">Download MP3</a> License: <a href=\"https://creativecommons.org/licenses/by/4.0/\">CC BY 4.0</a>"}}]
        """.trimIndent()
        val provider = NianxinFullProvider(credentials(), client(licensedBody, "application/json"))
        val track = provider.search("piano").tracks.single()
        val license = assertNotNull(track.license)
        assertEquals("CC BY", license.licenseType)
        assertEquals("https://creativecommons.org/licenses/by/4.0", license.licenseUrl)
        assertEquals("scottbuckley-wp:content-license-link", license.licenseSource)
        assertTrue(license.playLicense)
        assertTrue(license.attribution?.contains("Scott Buckley") == true)
        assertFalse(license.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))

        val noLicenseBody = """
            [{"id":6058,"link":"https://www.scottbuckley.com.au/library/no-license/","title":{"rendered":"No License"},
              "content":{"rendered":"<a href=\"https://www.scottbuckley.com.au/library/wp-content/uploads/2026/08/NoLicense.mp3\">MP3</a>"}}]
        """.trimIndent()
        val noLicenseProvider = NianxinFullProvider(credentials(), client(noLicenseBody, "application/json"))
        val noLicense = assertNotNull(noLicenseProvider.search("piano").tracks.single().license)
        assertEquals("UNKNOWN", noLicense.licenseType)
        assertEquals("scottbuckley-wp:missing-license-link", noLicense.licenseSource)
        assertTrue(noLicense.playLicense)
        assertFalse(noLicense.downloadLicense)
        assertFalse(noLicense.commercialUseAllowed)
        assertEquals(DownloadPermissionStatus.UNKNOWN, noLicense.downloadPermissionStatus)
    }

    @Test
    fun openGameArtSearchUnknownAndDetailLicenseParsed() = runTest {
        val searchHtml = """<div class="views-row"><a href="/content/jrpg2-piano">JRPG2 Piano</a></div>"""
        val provider = QdyOpenGameArtProvider(credentials(), client(searchHtml, "text/html"))
        val track = provider.search("piano").tracks.single()
        val license = assertNotNull(track.license)
        assertEquals("UNKNOWN", license.licenseType, "OpenGameArt 搜索页不含逐作品许可")
        assertEquals("opengameart-search:license-not-fetched", license.licenseSource)
        assertTrue(license.playLicense)
        assertFalse(license.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))

        val detailHtml = """
            <meta name="dcterms.title" content="JRPG2 Piano">
            <meta name="dcterms.creator" content="Tester">
            <div class="field-name-field-art-licenses"><a href="https://creativecommons.org/publicdomain/zero/1.0/">CC0</a></div>
            <a href="https://opengameart.org/sites/default/files/jrpg2-piano.mp3">Download</a>
        """.trimIndent()
        val detail = assertNotNull(
            OpenGameArtCatalogApi(HttpClient(MockEngine { error("不应发请求") })).parseDetail(detailHtml, "jrpg2-piano"),
        )
        assertEquals("CC0", detail.standardLicense?.code)
        assertEquals("Tester", detail.author)
        assertTrue(detail.audioUrl.endsWith("jrpg2-piano.mp3"))
    }
}
