package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.evaluateDownloadPermission
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.9：溯音替代与 V6 合法下载 Provider 的搜索、解析、来源标签与下载门禁测试。 */
class K69NewProvidersTest {

    private fun client(collection: String, identifier: String, fileName: String): HttpClient =
        HttpClient(MockEngine { request ->
            val url = request.url.toString()
            val body = when {
                "advancedsearch" in url -> """
                    {"response":{"docs":[{"identifier":"$identifier","title":["$fileName"],"creator":["开放作者"],"licenseurl":["https://creativecommons.org/publicdomain/mark/1.0/"]}]}}
                """.trimIndent()

                "/metadata/$identifier" in url -> """
                    {"metadata":{"identifier":"$identifier","title":["开放作品"],"creator":["开放作者"],"uploader":["开放作者"],"date":["1910"],"collection":["$collection"],"licenseurl":["https://creativecommons.org/publicdomain/mark/1.0/"],"rights":["Public domain. Sound recording and musical work first published 1910; statutory protection ended per Music Modernization Act, 17 U.S.C. sec. 1401."],"description":["作者本人发布；Digitized by Library of Congress Packard Campus."]},"d1":"ia001.us.archive.org","dir":"/0/items/$identifier","files":[{"name":"$fileName","length":"120","source":"original"}]}
                """.trimIndent()

                else -> return@MockEngine respond(
                    "",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "audio/mpeg"),
                )
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })

    @Test
    fun `suyin provider searches real collection model without download permission`() = runTest {
        val provider = SuyinAudioMusicProvider(
            InMemoryProviderCredentialStore(),
            client(SuyinAudioMusicCatalogApi.COLLECTION, "suyin-sample", "suyin.mp3"),
        )
        val result = provider.search("music")
        assertTrue(result.failure == null)
        assertEquals(1, result.tracks.size)
        val track = result.tracks.first()
        assertTrue(track.providerTags.contains("target:suyin"))
        assertTrue(track.license?.playLicense == true)
        assertFalse(evaluateDownloadPermission(track).allowed)
        val payload = provider.resolve(track, "")
        assertNotNull(payload)
        assertTrue(payload.url.startsWith("https://archive.org/download/suyin-sample/"))
    }

    @Test
    fun `v6 provider allows only explicit public domain downloads`() = runTest {
        val provider = V6LegalDownloadProvider(
            InMemoryProviderCredentialStore(),
            client(OpenSourceAudioDownloadCatalogApi.COLLECTION, "v6-sample", "v6.mp3"),
        )
        val result = provider.search("music")
        assertTrue(result.failure == null)
        assertEquals(1, result.tracks.size)
        val track = result.tracks.first()
        assertTrue(track.providerTags.contains("target:music-downloader-v6"))
        assertTrue(track.providerTags.contains("download-license:allow"))
        assertEquals("Public Domain Mark 1.0", track.license?.licenseType)
        assertTrue(evaluateDownloadPermission(track).allowed)
        assertTrue(track.license?.downloadPermissionEvidence?.contains("publicdomain") == true)
    }

    @Test
    fun `v6 provider rejects unknown download permission`() {
        val unknown = V6LegalDownloadProvider(
            InMemoryProviderCredentialStore(),
            client(OpenSourceAudioDownloadCatalogApi.COLLECTION, "v6-sample", "v6.mp3"),
        )
        assertNotNull(unknown)
        // 空 id / 非本 Provider 前缀不得被解析为可用播放地址。
        val track = MusicTrack(
            id = "other-provider:song",
            title = "x",
            artists = "",
            album = "",
            source = "other-provider",
            sourceType = TrackSourceType.Provider,
        )
        kotlinx.coroutines.test.runTest {
            assertEquals(null, unknown.resolve(track, ""))
        }
    }

    @Test
    fun `cc by items keep attribution and allow personal download only after self published verification`() {
        // K6.10：CC BY 保留署名条件、不按公有领域处理；作者本人发布并采用 CC BY 时，
        // 个人非商业原样保存可放行，但必须保留署名与来源证据；Suyin 仍只播放不下载。
        val ccByMetadata = """
            {"metadata":{"identifier":"ccby-sample","title":["CC BY 歌曲"],"creator":["开放作者"],"uploader":["开放作者"],"collection":["opensource_audio"],"licenseurl":["https://creativecommons.org/licenses/by/4.0/"],"description":["作者本人发布"]},"d1":"ia001.us.archive.org","dir":"/0/items/ccby-sample","files":[{"name":"song.mp3","length":"120","source":"original"}]}
        """.trimIndent()
        val noop = HttpClient(MockEngine { error("本测试只用生产解析函数") })
        val v6Tracks = OpenSourceAudioDownloadCatalogApi(noop).parseMetadata(ccByMetadata)
        assertEquals(1, v6Tracks.size)
        val v6Track = v6Tracks.single()
        assertTrue(v6Track.downloadAllowed, "作者本人发布 CC BY 应允许个人原样保存并保留署名")
        assertEquals(IaRightsBasis.AUTHOR_SELF_PUBLISHED, v6Track.rightsBasis)
        assertTrue(v6Track.licenseInfo.requiresAttribution)
        assertTrue(iaCommercialUseAllowed(v6Track.licenseInfo, v6Track.rightsBasis))
        assertTrue(iaDerivativesAllowed(v6Track.licenseInfo, v6Track.rightsBasis))
        assertTrue(v6Track.downloadEvidence.contains("保留署名"))
        val suyinCcBy = ccByMetadata.replace("opensource_audio", "audio_music")
        val suyinTracks = SuyinAudioMusicCatalogApi(noop).parseMetadata(suyinCcBy)
        assertEquals(1, suyinTracks.size)
        assertTrue(suyinTracks.single().playable)
        assertFalse(suyinTracks.single().downloadAllowed)
        assertEquals(IaRightsBasis.AUTHOR_SELF_PUBLISHED, suyinTracks.single().rightsBasis)
    }

    @Test
    fun `cc by nc and nd keep noncommercial and no derivative conditions in download permission`() {
        val noop = HttpClient(MockEngine { error("本测试只用生产解析函数") })
        fun metadata(licenseUrl: String, identifier: String): String = """
            {"metadata":{"identifier":"$identifier","title":["条件歌曲"],"creator":["开放作者"],"uploader":["开放作者"],"collection":["opensource_audio"],"licenseurl":["$licenseUrl"],"description":["作者本人发布"]},"d1":"ia001.us.archive.org","dir":"/0/items/$identifier","files":[{"name":"song.mp3","length":"120","source":"original"}]}
        """.trimIndent()

        val nc = OpenSourceAudioDownloadCatalogApi(noop)
            .parseMetadata(metadata("https://creativecommons.org/licenses/by-nc/4.0/", "cc-by-nc-sample")).single()
        assertTrue(nc.playable)
        assertTrue(nc.downloadAllowed)
        assertFalse(iaCommercialUseAllowed(nc.licenseInfo, nc.rightsBasis))
        assertTrue(iaDerivativesAllowed(nc.licenseInfo, nc.rightsBasis))
        assertEquals(
            org.feeluown.mobile.DownloadPermissionStatus.CONDITIONAL_NONCOMMERCIAL,
            iaDownloadPermissionStatus(nc.licenseInfo, nc.rightsBasis),
        )

        val nd = OpenSourceAudioDownloadCatalogApi(noop)
            .parseMetadata(metadata("https://creativecommons.org/licenses/by-nd/4.0/", "cc-by-nd-sample")).single()
        assertTrue(nd.playable)
        assertTrue(nd.downloadAllowed)
        assertFalse(iaDerivativesAllowed(nd.licenseInfo, nd.rightsBasis))
        assertTrue(nd.licenseInfo.noDerivatives)
        assertTrue(nd.downloadEvidence.contains("禁止演绎"))

        val unknown = OpenSourceAudioDownloadCatalogApi(noop)
            .parseMetadata(metadata("https://example.invalid/custom-license", "unknown-license-sample")).single()
        assertFalse(unknown.playable)
        assertFalse(unknown.downloadAllowed)
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, unknown.rightsStatus)
    }

    @Test
    fun `pdm without verified public domain basis is rejected even with self published creator`() {
        val pdmNoBasis = """
            {"metadata":{"identifier":"pdm-no-basis","title":["只有 PDM 标签"],"creator":["开放作者"],"uploader":["开放作者"],"collection":["opensource_audio"],"licenseurl":["https://creativecommons.org/publicdomain/mark/1.0/"]},"d1":"ia001.us.archive.org","dir":"/0/items/pdm-no-basis","files":[{"name":"song.mp3","length":"120","source":"original"}]}
        """.trimIndent()
        val noop = HttpClient(MockEngine { error("本测试只用生产解析函数") })
        val v6Tracks = OpenSourceAudioDownloadCatalogApi(noop).parseMetadata(pdmNoBasis)
        assertEquals(1, v6Tracks.size)
        assertFalse(v6Tracks.single().playable)
        assertFalse(v6Tracks.single().downloadAllowed)
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, v6Tracks.single().rightsStatus)
    }
}
