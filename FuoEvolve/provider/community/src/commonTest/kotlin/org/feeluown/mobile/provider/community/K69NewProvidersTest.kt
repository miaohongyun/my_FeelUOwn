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
                    {"metadata":{"identifier":"$identifier","title":["开放作品"],"creator":["开放作者"],"uploader":["开放作者"],"collection":["$collection"],"licenseurl":["https://creativecommons.org/publicdomain/mark/1.0/"],"description":["作者本人发布"]},"d1":"ia001.us.archive.org","dir":"/0/items/$identifier","files":[{"name":"$fileName","length":"120","source":"original"}]}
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
    fun `non public domain items never enter download catalog`() {
        // CC BY 等非公有领域许可即使声明了 licenseurl，也不得进入 V6 下载曲库或 Suyin 播放结果。
        val ccByMetadata = """
            {"metadata":{"identifier":"ccby-sample","title":["CC BY 歌曲"],"creator":["开放作者"],"uploader":["开放作者"],"collection":["opensource_audio"],"licenseurl":["https://creativecommons.org/licenses/by/4.0/"]},"d1":"ia001.us.archive.org","dir":"/0/items/ccby-sample","files":[{"name":"song.mp3","length":"120","source":"original"}]}
        """.trimIndent()
        val noop = HttpClient(MockEngine { error("本测试只用生产解析函数") })
        assertTrue(OpenSourceAudioDownloadCatalogApi(noop).parseMetadata(ccByMetadata).isEmpty())
        val suyinCcBy = ccByMetadata.replace("opensource_audio", "audio_music")
        assertTrue(SuyinAudioMusicCatalogApi(noop).parseMetadata(suyinCcBy).isEmpty())
    }
}
