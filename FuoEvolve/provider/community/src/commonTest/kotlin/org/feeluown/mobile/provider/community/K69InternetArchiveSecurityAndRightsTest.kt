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

/** K6.9：Internet Archive 版权链准入、永久下载地址与重定向安全回归测试。 */
class K69InternetArchiveSecurityAndRightsTest {

    @Test
    fun `public domain mark and cc zero are parsed separately`() {
        val pdm = parseIaLicense("https://creativecommons.org/publicdomain/mark/1.0/", null)
        val cc0 = parseIaLicense("https://creativecommons.org/publicdomain/zero/1.0/", null)
        val ccBy = parseIaLicense("https://creativecommons.org/licenses/by/4.0/", null)
        assertEquals(IaLicenseKind.PUBLIC_DOMAIN_MARK, pdm.kind)
        assertEquals("Public Domain Mark 1.0", pdm.displayName)
        assertEquals(IaLicenseKind.CC0, cc0.kind)
        assertEquals("CC0", cc0.displayName)
        assertEquals(IaLicenseKind.CC_BY, ccBy.kind)
        assertEquals("CC BY", ccBy.displayName)
    }

    @Test
    fun `commercial recording without authorization chain stays unverified`() {
        val license = parseIaLicense("https://creativecommons.org/licenses/by-nc-nd/4.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                creator = "Faye Wong",
                uploader = "archive-uploader",
                description = "Commercial CD rip from Warner",
            ),
        )
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, decision.status)
    }

    @Test
    fun `creator self published item with cc license is playable`() {
        val license = parseIaLicense("https://creativecommons.org/licenses/by/4.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(creator = "独立音乐人 A", uploader = "独立音乐人 A", description = "作者本人发布"),
        )
        assertEquals(IaRightsStatus.VERIFIED_OPEN, decision.status)
    }

    @Test
    fun `build download url rejects unsafe identifiers and files`() {
        assertNotNull(buildInternetArchiveDownloadUrl("valid-item_1", "01 歌.mp3"))
        assertNull(buildInternetArchiveDownloadUrl("../escape", "a.mp3"))
        assertNull(buildInternetArchiveDownloadUrl("valid-item", "../a.mp3"))
        assertNull(buildInternetArchiveDownloadUrl("valid-item", "a\\b.mp3"))
        assertNull(buildInternetArchiveDownloadUrl("valid-item", "a.mp3\u0000"))
    }

    @Test
    fun `host and path validation use full boundaries`() {
        assertTrue(validateInternetArchiveStorageHost("ia801809.us.archive.org"))
        assertTrue(validateInternetArchiveStorageHost("dn720303.ca.archive.org"))
        assertFalse(validateInternetArchiveStorageHost("archive.org.evil.example"))
        assertFalse(validateInternetArchiveStorageHost("127.0.0.1"))
        assertFalse(validateInternetArchiveStorageHost("localhost"))
        assertTrue(validateInternetArchiveDir("/0/items/53196-2", "53196-2"))
        assertFalse(validateInternetArchiveDir("/0/items/../secret", "53196-2"))
        assertFalse(validateInternetArchiveDir("/0\\items\\53196-2", "53196-2"))
        assertFalse(validateInternetArchiveDir("/0/items/%2e%2e", "53196-2"))
        assertTrue(
            validateInternetArchiveUrl(
                "https://archive.org/download/53196-2/01%20%E5%85%89%E6%98%8E%E8%A1%8C.mp3",
                requireDownloadPath = true,
            ),
        )
        assertFalse(
            validateInternetArchiveUrl(
                "https://archive.org.evil.example/download/53196-2/a.mp3",
                requireDownloadPath = true,
            ),
        )
        assertFalse(validateInternetArchiveUrl("http://archive.org/download/53196-2/a.mp3", true))
        assertFalse(validateInternetArchiveUrl("https://user@archive.org/download/53196-2/a.mp3", true))
        assertFalse(validateInternetArchiveUrl("https://archive.org:8443/download/53196-2/a.mp3", true))
    }

    @Test
    fun `valid ia redirect is followed only inside allowlist`() = runTest {
        val client = HttpClient(MockEngine { request ->
            if (request.url.toString().startsWith("https://archive.org/download/")) {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
            } else {
                respond("", HttpStatusCode.OK)
            }
        }).config { followRedirects = false }
        assertTrue(
            validateInternetArchiveAudioUrl(
                client,
                "https://archive.org/download/53196-2/a.mp3",
            ),
        )
    }

    @Test
    fun `cross host redirect is rejected`() = runTest {
        val client = HttpClient(MockEngine { request ->
            if (request.url.toString().startsWith("https://archive.org/download/")) {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://evil.example/steal.mp3"),
                )
            } else {
                respond("", HttpStatusCode.OK)
            }
        }).config { followRedirects = false }
        assertFalse(
            validateInternetArchiveAudioUrl(
                client,
                "https://archive.org/download/53196-2/a.mp3",
            ),
        )
    }
}
