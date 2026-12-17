package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.DownloadPermissionStatus
import org.feeluown.mobile.canDownloadTrack
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.6：ccMixter 逐曲 CC 许可完整矩阵与 open.audio 曲目级许可映射测试。
 *
 * 只验证曲目级许可证解析与结构化映射；历史脚本仓库的许可证冲突属于另一条证据链，
 * 不得与 ccMixter 曲目许可混为一谈（见 K6.6 报告与 K66TargetProgressMatrix）。
 */
class CcLicenseMatrixTest {

    private val combos = listOf(
        // code, url, commercial, derivatives
        listOf("BY", "https://creativecommons.org/licenses/by/4.0/", "true", "true"),
        listOf("BY-SA", "https://creativecommons.org/licenses/by-sa/4.0/", "true", "true"),
        listOf("BY-NC", "https://creativecommons.org/licenses/by-nc/4.0/", "false", "true"),
        listOf("BY-NC-SA", "https://creativecommons.org/licenses/by-nc-sa/4.0/", "false", "true"),
        listOf("BY-ND", "https://creativecommons.org/licenses/by-nd/4.0/", "true", "false"),
        listOf("BY-NC-ND", "https://creativecommons.org/licenses/by-nc-nd/4.0/", "false", "false"),
        listOf("CC0", "https://creativecommons.org/publicdomain/zero/1.0/", "true", "true"),
    )

    @Test
    fun standardCcLicenseParserRecognizesAllSevenCombinations() {
        combos.forEach { (code, url, commercial, derivatives) ->
            val parsed = parseStandardCcLicense(url)
            assertNotNull(parsed, "标准 CC 许可必须识别：$code")
            assertEquals(code, parsed.code)
            assertEquals(url, parsed.url)
            // 用代码提示也能识别（open.audio 只给 license 代码，没有 URL）。
            val codeHint = if (code == "CC0") "cc0-1.0" else "cc-${code.lowercase()}-4.0"
            val fromCode = parseStandardCcLicense(null, codeHint)
            assertNotNull(fromCode, "代码提示必须识别：$code")
            assertEquals(code, fromCode.code)
            assertEquals(commercial, commercialUseExpectation(code).toString())
            assertEquals(derivatives, derivativesExpectation(code).toString())
        }
    }

    private fun commercialUseExpectation(code: String): Boolean = "NC" !in code

    private fun derivativesExpectation(code: String): Boolean = "ND" !in code

    @Test
    fun nonStandardLicenseIsNotMisrepresentedAsStandardCc() {
        assertNull(parseStandardCcLicense("https://creativecommons.org/licenses/sampling+/1.0/", "Sampling+"))
        assertNull(parseStandardCcLicense(null, "All rights reserved"))
        assertNull(parseStandardCcLicense("", ""))
        assertNull(parseStandardCcLicense("https://example.com/license"))
    }

    @Test
    fun ccMixterTrackMappingFollowsEachLicenseCombo() = runTest {
        combos.forEach { (code, url, commercial, derivatives) ->
            val body = ccMixterFixture(licenseUrl = url, licenseName = "License $code")
            val provider = StellarwaveIndependentProvider(
                providerCredentials = InMemoryProviderCredentialStore(),
                httpClient = HttpClient(
                    MockEngine {
                        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    },
                ),
            )
            val track = provider.search("jazz").tracks.single()
            assertTrue(track.providerTags.contains("cc:$code"), "标签必须保留 cc:$code")
            assertTrue(track.providerTags.contains("license-url:$url"))
            val license = assertNotNull(track.license, "$code 必须有结构化许可")
            assertEquals(if (code == "CC0") "CC0" else "CC $code", license.licenseType)
            assertEquals(url, license.licenseUrl)
            assertTrue(license.playLicense)
            assertFalse(license.downloadLicense, "$code 也不得自动视为可下载")
            assertEquals(commercial.toBoolean(), license.commercialUseAllowed, "$code 商用判定错误")
            assertEquals(derivatives.toBoolean(), license.derivativesAllowed, "$code 演绎判定错误")
            assertTrue(license.redistributionAllowed, "CC 许可允许原样再分发")
            assertEquals("ccmixter-api:license_url", license.licenseSource)
            assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
            assertEquals(url, license.downloadPermissionEvidence)
            assertFalse(canDownloadTrack(track), "$code 未知下载授权必须被下载门禁拒绝")
        }
    }

    @Test
    fun ccMixterNonStandardLicenseKeepsOriginalNameAndConservativeFlags() = runTest {
        val body = ccMixterFixture(
            licenseUrl = "https://creativecommons.org/licenses/sampling+/1.0/",
            licenseName = "Sampling+",
        )
        val provider = StellarwaveIndependentProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            httpClient = HttpClient(
                MockEngine {
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            ),
        )
        val track = provider.search("jazz").tracks.single()
        assertFalse(track.providerTags.any { it.startsWith("cc:") }, "非标准许可不得伪造标准 CC 标签")
        val license = assertNotNull(track.license)
        assertEquals("Sampling+", license.licenseType, "必须保留原始许可名")
        assertTrue(license.playLicense, "来源标注了许可链接，允许在线播放")
        assertFalse(license.commercialUseAllowed)
        assertFalse(license.derivativesAllowed)
        assertFalse(license.redistributionAllowed)
        assertFalse(license.downloadLicense)
        assertEquals(DownloadPermissionStatus.UNKNOWN, license.downloadPermissionStatus)
        assertFalse(canDownloadTrack(track))
    }

    @Test
    fun openAudioTrackLicenseMappingUsesTrackLevelLicenseCode() = runTest {
        val body = """
            {"results":[
              {"id":1,"title":"By Track","content_category":"music","is_playable":true,"license":"cc-by-4.0",
               "listen_url":"/api/v2/listen/u1/","uploads":[{"duration":100,"listen_url":"/api/v2/listen/u1/?upload=w1"}]},
              {"id":2,"title":"BySa Track","content_category":"music","is_playable":true,"license":"cc-by-sa-4.0",
               "listen_url":"/api/v2/listen/u2/","uploads":[{"duration":100,"listen_url":"/api/v2/listen/u2/?upload=w2"}]},
              {"id":3,"title":"ByNc Track","content_category":"music","is_playable":true,"license":"cc-by-nc-4.0",
               "listen_url":"/api/v2/listen/u3/","uploads":[{"duration":100,"listen_url":"/api/v2/listen/u3/?upload=w3"}]},
              {"id":4,"title":"Cc0 Track","content_category":"music","is_playable":true,"license":"cc0-1.0",
               "listen_url":"/api/v2/listen/u4/","uploads":[{"duration":100,"listen_url":"/api/v2/listen/u4/?upload=w4"}]},
              {"id":5,"title":"Unknown Track","content_category":"music","is_playable":true,"license":null,
               "listen_url":"/api/v2/listen/u5/","uploads":[{"duration":100,"listen_url":"/api/v2/listen/u5/?upload=w5"}]}
            ]}
        """.trimIndent()
        val provider = YuanliIndependentProvider(
            providerCredentials = InMemoryProviderCredentialStore(),
            httpClient = HttpClient(
                MockEngine {
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            ),
        )
        val tracks = provider.search("piano").tracks.associateBy { it.title }
        assertEquals(setOf("By Track", "BySa Track", "ByNc Track", "Cc0 Track", "Unknown Track"), tracks.keys)

        assertEquals("CC BY", tracks.getValue("By Track").license?.licenseType)
        assertTrue(tracks.getValue("By Track").license?.commercialUseAllowed == true)
        assertEquals("CC BY-SA", tracks.getValue("BySa Track").license?.licenseType)
        assertTrue(tracks.getValue("BySa Track").license?.derivativesAllowed == true)
        assertEquals("CC BY-NC", tracks.getValue("ByNc Track").license?.licenseType)
        assertFalse(tracks.getValue("ByNc Track").license?.commercialUseAllowed == true)
        assertEquals("CC0", tracks.getValue("Cc0 Track").license?.licenseType)
        assertTrue(tracks.getValue("Cc0 Track").license?.commercialUseAllowed == true)

        val unknown = tracks.getValue("Unknown Track")
        assertEquals("UNKNOWN", unknown.license?.licenseType, "缺失许可代码必须保守为 UNKNOWN")
        assertTrue(unknown.license?.playLicense == true)
        assertFalse(unknown.license?.downloadLicense == true)
        tracks.values.forEach { track ->
            assertFalse(canDownloadTrack(track), "open.audio 未知下载授权必须被下载门禁拒绝")
            assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)
        }
    }

    private fun ccMixterFixture(licenseUrl: String, licenseName: String): String = """
        [
          {
            "upload_id": 71581,
            "upload_name": "Valley Breeze",
            "user_name": "Javolenus",
            "file_page_url": "https://ccmixter.org/files/Javolenus/71581",
            "license_url": "$licenseUrl",
            "license_name": "$licenseName",
            "files": [
              {
                "file_nicname": "mp3",
                "file_format_info": { "mime_type": "audio/mpeg", "ps": "3:01" },
                "download_url": "https://ccmixter.org/content/Javolenus/Valley_Breeze.mp3"
              }
            ]
          }
        ]
    """.trimIndent()
}
