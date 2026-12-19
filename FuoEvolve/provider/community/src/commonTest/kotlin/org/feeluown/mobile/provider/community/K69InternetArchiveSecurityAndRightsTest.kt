package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.PlaybackPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

    @Test
    fun `head valid but get malicious redirect is rejected`() = runTest {
        val methods = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            methods += request.method.value
            when {
                request.method == HttpMethod.Head -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
                request.url.toString().startsWith("https://archive.org/download/") -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://evil.example/steal.mp3"),
                )
                else -> respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
            }
        }).config { followRedirects = false }
        val result = resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3")
        assertIs<IaAudioResolution.Rejected>(result)
        assertTrue(result.reason.contains("安全校验") || result.reason.contains("初始音频地址") || result.reason.contains("重定向"))
        assertTrue(methods.none { it == HttpMethod.Head.value }, "K6.10 必须用真实 GET 解析重定向，不能只做 HEAD 预检")
    }

    @Test
    fun `head and get different locations never trust head`() = runTest {
        val client = HttpClient(MockEngine { request ->
            when {
                request.method == HttpMethod.Head -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
                request.url.toString().startsWith("https://archive.org/download/") -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "http://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
                else -> respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
            }
        }).config { followRedirects = false }
        assertFalse(validateInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3"))
    }

    @Test
    fun `relative redirect location is resolved inside allowlist`() = runTest {
        val requested = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requested += request.url.toString()
            if (request.url.toString() == "https://archive.org/download/53196-2/a.mp3") {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "../../0/items/53196-2/a.mp3"),
                )
            } else {
                respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
            }
        }).config { followRedirects = false }
        val result = resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3")
        val allowed = assertIs<IaAudioResolution.Allowed>(result)
        assertEquals("https://archive.org/0/items/53196-2/a.mp3", allowed.finalUrl)
        assertTrue(requested.none { it.contains("evil") })
    }

    @Test
    fun `multi hop redirect within allowlist succeeds and is fixed to final url`() = runTest {
        val client = HttpClient(MockEngine { request ->
            when (request.url.toString()) {
                "https://archive.org/download/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://www.archive.org/download/53196-2/a.mp3"),
                )
                "https://www.archive.org/download/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
                "https://ia801809.us.archive.org/0/items/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.PartialContent,
                    headersOf(HttpHeaders.ContentType, "audio/mpeg"),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }).config { followRedirects = false }
        val result = resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3")
        val allowed = assertIs<IaAudioResolution.Allowed>(result)
        assertEquals("https://ia801809.us.archive.org/0/items/53196-2/a.mp3", allowed.finalUrl)
        assertEquals(206, allowed.statusCode)
    }

    @Test
    fun `redirect loop is rejected`() = runTest {
        val client = HttpClient(MockEngine { request ->
            when (request.url.toString()) {
                "https://archive.org/download/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://www.archive.org/download/53196-2/a.mp3"),
                )
                "https://www.archive.org/download/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://archive.org/download/53196-2/a.mp3"),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }).config { followRedirects = false }
        val result = resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3")
        val rejected = assertIs<IaAudioResolution.Rejected>(result)
        assertTrue(rejected.reason.contains("循环"))
    }

    @Test
    fun `non https and missing or malformed location are rejected`() = runTest {
        val cases = listOf(
            "http://ia801809.us.archive.org/0/items/53196-2/a.mp3",
            "",
            "https://evil.example/a.mp3",
            "https://ia801809.us.archive.org/0/items/53196-2/a.mp3\\evil",
        )
        for (location in cases) {
            val client = HttpClient(MockEngine {
                if (location.isEmpty()) {
                    respond("", HttpStatusCode.Found)
                } else {
                    respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, location))
                }
            }).config { followRedirects = false }
            val result = resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3")
            assertIs<IaAudioResolution.Rejected>(result, "Location=$location 应被拒绝")
        }
    }

    @Test
    fun `allowed host non audio path is rejected before request`() = runTest {
        val requested = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requested += request.url.toString()
            if (request.url.toString() == "https://archive.org/download/53196-2/a.mp3") {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/cover.jpg"),
                )
            } else {
                respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
            }
        }).config { followRedirects = false }
        val result = resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3")
        assertIs<IaAudioResolution.Rejected>(result)
        assertEquals(1, requested.size, "非音频路径应在发起下一跳前被拒绝")
        assertEquals("https://archive.org/download/53196-2/a.mp3", requested.single())
    }

    @Test
    fun `final non audio content type is rejected`() = runTest {
        val client = HttpClient(MockEngine { request ->
            if (request.url.toString().startsWith("https://archive.org/download/")) {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
            } else {
                respond("<html>blocked</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            }
        }).config { followRedirects = false }
        assertIs<IaAudioResolution.Rejected>(
            resolveInternetArchiveAudioUrl(client, "https://archive.org/download/53196-2/a.mp3"),
        )
    }

    @Test
    fun `pdm without public domain basis is not playable and never grants download`() {
        val license = parseIaLicense("https://creativecommons.org/publicdomain/mark/1.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "pdm-only",
                title = "Only PDM tag",
                creator = "独立音乐人 A",
                uploader = "独立音乐人 A",
                description = "作者本人发布",
                collection = "opensource_audio",
            ),
        )
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, decision.status)
        assertFalse(decision.basis.allowsPersonalDownload())
        assertNotNull(decision.rightsEvidence)
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, decision.rightsEvidence.verificationStatus)
    }

    @Test
    fun `cc by nc nd keeps attribution noncommercial and no derivatives conditions`() {
        val license = parseIaLicense("https://creativecommons.org/licenses/by-nc-nd/4.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "cc-conditions",
                title = "条件作品",
                creator = "独立音乐人 A",
                uploader = "独立音乐人 A",
                description = "作者本人发布",
            ),
        )
        assertEquals(IaRightsStatus.VERIFIED_OPEN, decision.status)
        assertEquals(IaRightsBasis.AUTHOR_SELF_PUBLISHED, decision.basis)
        assertTrue(license.requiresAttribution)
        assertTrue(license.nonCommercialOnly)
        assertTrue(license.noDerivatives)
        assertFalse(iaCommercialUseAllowed(license, decision.basis))
        assertFalse(iaDerivativesAllowed(license, decision.basis))
        assertFalse(decision.basis.allowsPersonalDownload())
    }

    @Test
    fun `rights evidence records all required fields`() {
        val license = parseIaLicense("https://creativecommons.org/licenses/by/4.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "evidence-fields",
                title = "证据样本",
                date = "2024",
                creator = "独立音乐人 A",
                uploader = "独立音乐人 A",
                rightsHolder = "独立音乐人 A",
                rights = "作者保留署名",
                description = "作者本人发布",
                collection = "audio_music",
            ),
        )
        val e = decision.rightsEvidence
        assertTrue(e.workIdentity.contains("evidence-fields"))
        assertEquals("独立音乐人 A", e.author)
        assertEquals("独立音乐人 A", e.rightsHolder)
        assertEquals("独立音乐人 A", e.uploader)
        assertEquals("作者保留署名", e.originalRightsStatement)
        assertTrue(e.licenseOrPublicDomainBasis.contains("CC BY"))
        assertTrue(e.evidenceSource.contains("archive.org/metadata/evidence-fields"))
        assertEquals(IaRightsStatus.VERIFIED_OPEN, e.verificationStatus)
        assertTrue(e.verifiedAt.isNotBlank())
    }

    @Test
    fun `cc0 self published item is verified open and allows personal download`() {
        val license = parseIaLicense("https://creativecommons.org/publicdomain/zero/1.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "cc0-self",
                title = "CC0 自发布",
                creator = "独立音乐人 A",
                uploader = "独立音乐人 A@example.com",
                collection = "opensource_audio",
            ),
        )
        assertEquals(IaRightsStatus.VERIFIED_OPEN, decision.status)
        assertEquals(IaRightsBasis.CC0_DEDICATION, decision.basis)
        assertTrue(iaPersonalDownloadAllowed(license, decision.basis))
        assertEquals(
            org.feeluown.mobile.DownloadPermissionStatus.ALLOWED_PERSONAL,
            iaDownloadPermissionStatus(license, decision.basis),
        )
    }

    @Test
    fun `cc0 without author identity or permission stays unverified and not downloadable`() {
        val license = parseIaLicense("https://creativecommons.org/publicdomain/zero/1.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "cc0-unverified",
                title = "只贴 CC0 标签",
                creator = "原唱歌手",
                uploader = "uploader@example.com",
                collection = "opensource_audio",
            ),
        )
        assertEquals(IaRightsStatus.RIGHTS_UNVERIFIED, decision.status)
        assertEquals(IaRightsBasis.UNVERIFIED, decision.basis)
        assertFalse(iaPersonalDownloadAllowed(license, decision.basis))
        assertEquals(
            org.feeluown.mobile.DownloadPermissionStatus.UNKNOWN,
            iaDownloadPermissionStatus(license, decision.basis),
        )
    }

    @Test
    fun `pdm with both work and recording evidence is verified open and allows personal download`() {
        val license = parseIaLicense("https://creativecommons.org/publicdomain/mark/1.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "pdm-full-basis",
                title = "完整公有领域依据",
                date = "1910",
                creator = "历史作者",
                uploader = "馆藏上传者",
                rights = "Public domain. Sound recording and musical work first published 1910; " +
                    "statutory protection ended per Music Modernization Act, 17 U.S.C. sec. 1401.",
                description = "Digitized by Library of Congress Packard Campus.",
                collection = "78rpm",
            ),
        )
        assertEquals(IaRightsStatus.VERIFIED_OPEN, decision.status)
        assertEquals(IaRightsBasis.PUBLIC_DOMAIN_VERIFIED, decision.basis)
        assertTrue(iaPersonalDownloadAllowed(license, decision.basis))
        assertTrue(decision.rightsEvidence.workCopyrightBasis.contains("底层作品"))
        assertTrue(decision.rightsEvidence.recordingCopyrightBasis.contains("录音制品"))
    }

    @Test
    fun `pdm recording only basis is quarantined as recording pd work unverified`() {
        val license = parseIaLicense("https://creativecommons.org/publicdomain/mark/1.0/", null)
        val decision = evaluateIaRights(
            license,
            IaRightsMetadata(
                identifier = "pdm-recording-only",
                title = "仅录音依据",
                date = "1916-10-26",
                creator = "Victor Band",
                uploader = "loc-uploader",
                rights = "Public domain. Sound recording first published 1916; statutory protection ended " +
                    "per Music Modernization Act, 17 U.S.C. sec. 1401 (100 years after publication + transition).",
                description = "Digitized by Library of Congress Packard Campus for National Jukebox.",
                collection = "78rpm",
            ),
        )
        assertEquals(IaRightsStatus.RECORDING_PD_WORK_UNVERIFIED, decision.status)
        assertEquals(IaRightsBasis.UNVERIFIED, decision.basis)
        assertFalse(iaPersonalDownloadAllowed(license, decision.basis))
        assertTrue(decision.rightsEvidence.workCopyrightBasis.contains("未单独核验"))
    }

    @Test
    fun `playback boundary revalidates internet archive redirects and fixes final url`() = runTest {
        val client = HttpClient(MockEngine { request ->
            when (request.url.toString()) {
                "https://archive.org/download/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://ia801809.us.archive.org/0/items/53196-2/a.mp3"),
                )
                "https://ia801809.us.archive.org/0/items/53196-2/a.mp3" -> respond(
                    "",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "audio/mpeg"),
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        }).config { followRedirects = false }
        val payload = PlaybackPayload(
            url = "https://archive.org/download/53196-2/a.mp3",
            title = "test",
            artists = "test",
            album = "test",
            source = "changqing-internetarchive",
        )
        val resolved = assertNotNull(resolveInternetArchivePlaybackUrl(client, payload))
        assertEquals("https://ia801809.us.archive.org/0/items/53196-2/a.mp3", resolved.url)
        assertTrue(resolved.urlResolvedByControlledNetwork)
    }

    @Test
    fun `playback boundary rejects malicious redirect even for already pinned payload`() = runTest {
        val requested = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requested += request.url.toString()
            if (request.url.toString().startsWith("https://ia801809.us.archive.org/")) {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "https://evil.example/steal.mp3"),
                )
            } else {
                respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "audio/mpeg"))
            }
        }).config { followRedirects = false }
        val pinned = PlaybackPayload(
            url = "https://ia801809.us.archive.org/0/items/53196-2/a.mp3",
            title = "test",
            artists = "test",
            album = "test",
            source = "changqing-internetarchive",
            urlResolvedByControlledNetwork = true,
        )
        assertNull(resolveInternetArchivePlaybackUrl(client, pinned))
        assertTrue(requested.none { it.contains("evil.example") }, "恶意 Location 不得被请求")
    }

    @Test
    fun `playback boundary leaves non internet archive payload unchanged`() = runTest {
        val client = HttpClient(MockEngine { error("非 IA 来源不应触发受控 GET 重定向检查") })
        val payload = PlaybackPayload(
            url = "https://upload.wikimedia.org/wikipedia/commons/a.mp3",
            title = "test",
            artists = "test",
            album = "test",
            source = "tongyi-wikimedia",
        )
        val resolved = assertNotNull(resolveInternetArchivePlaybackUrl(client, payload))
        assertEquals(payload, resolved)
        assertFalse(resolved.urlResolvedByControlledNetwork)
    }
}
