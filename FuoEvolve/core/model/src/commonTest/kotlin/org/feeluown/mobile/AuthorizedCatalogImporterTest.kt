package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthorizedCatalogImporterTest {
    private val now = "2026-12-21T10:00:00+08:00"
    private val licenseSha256 = "a".repeat(64)

    private fun request(
        isTestFixture: Boolean = false,
        licenseDocumentPath: String? = "licenses/demo-artist-2026.pdf",
        permissionToStream: Boolean = true,
        masterFileEvidence: AuthorizedFileEvidence? = verifiedMasterEvidence(),
        licenseFileEvidence: AuthorizedFileEvidence? = verifiedLicenseEvidence(),
        contactRecord: AuthorContactRecord? = verifiedContactRecord(),
        reviewStatus: AuthorizedCatalogReviewStatus = AuthorizedCatalogReviewStatus.APPROVED,
        streamPermissionEvidencePath: String? = "licenses/stream-permission.pdf",
    ): AuthorizedCatalogImportRequest {
        val chain = RightsChainEvidence(
            authorIdentity = "独立音乐人示例（本人）",
            workCopyrightEvidence = "词曲著作权声明：demo-artist-work-2026.pdf",
            recordingCopyrightEvidence = "录音制品权声明：demo-artist-master-2026.pdf",
            performerEvidence = "本人演唱，无其他表演者",
            thirdPartyVoiceBankEvidence = "无第三方声库",
            streamPermissionEvidencePath = streamPermissionEvidencePath,
            cachePermissionEvidencePath = "licenses/cache-permission.pdf",
            permissionToStream = permissionToStream,
            permissionToCache = true,
            permissionToDownload = false,
            permissionToTranscode = false,
            commercialUseAllowed = false,
            attributionRequired = true,
            territory = listOf("CN"),
            validFrom = "2026-12-01",
            validUntil = "2028-12-01",
            withdrawalMechanism = "作者书面通知后 7 日内下架",
        )
        val license = TrackLicense(
            licenseType = "ORIGINAL-AUTHORIZATION-2026",
            licenseUrl = "licenses/demo-artist-2026.pdf",
            attribution = "示例音乐人",
            playLicense = true,
            downloadLicense = false,
            licenseVerifiedAt = now,
            licenseSource = "author-email-2026-12-20",
        )
        return AuthorizedCatalogImportRequest(
            catalogId = "orig-0001",
            title = "示例原创曲目",
            artists = listOf(ArtistRef(name = "示例音乐人")),
            album = "示例原创专辑",
            language = "zh",
            originalMasterPath = "masters/orig-0001-master.flac",
            distributionPath = "distribution/orig-0001-16bit.flac",
            licenseDocumentPath = licenseDocumentPath,
            licenseDocumentSha256 = licenseSha256,
            masterFileEvidence = masterFileEvidence,
            licenseFileEvidence = licenseFileEvidence,
            contactRecord = contactRecord,
            reviewStatus = reviewStatus,
            reviewer = "reviewer-01",
            reviewedAt = now,
            rightsChain = chain,
            rights = catalogRightsFromLicense(license, cachePermission = RightsPermissionStatus.ALLOWED),
            attributionText = "《示例原创曲目》 示例音乐人",
            masterProvenance = "author_original_master",
            isTestFixture = isTestFixture,
            now = now,
        )
    }

    @Test
    fun importsValidAuthorizedOriginalTrack() {
        val result = AuthorizedCatalogImporter.import(request(), flacBytes())
        assertTrue(result.accepted, result.errors.toString())
        val entry = assertNotNull(result.entry)
        assertEquals(AuthorizedCatalogStatus.ACTIVE, entry.status)
        assertEquals(AuthorizedCatalogReviewStatus.APPROVED, entry.reviewStatus)
        assertTrue(entry.isProductionUsable)
        assertEquals(64, entry.sha256.length)
        assertEquals(QualityTier.LOSSLESS_VERIFIED, entry.quality.qualityTier)
        assertTrue(AuthorizedCatalogPolicy.canStream(entry))
        assertFalse(AuthorizedCatalogPolicy.canDownload(entry))
        val candidate = assertNotNull(AuthorizedCatalogImporter.toCatalogCandidate(entry))
        assertEquals(SourceTrustTier.AUTHORIZED_ONLINE, candidate.trustTier)
        assertTrue(candidate.isFullTrack)
        assertEquals("authorized-original", candidate.providerId)
    }

    @Test
    fun rejectsMissingLicenseDocumentAndStreamPermission() {
        val missingLicense = AuthorizedCatalogImporter.import(
            request(licenseDocumentPath = " "),
            flacBytes(),
        )
        assertFalse(missingLicense.accepted)
        assertTrue(missingLicense.errors.any { it.contains("授权文件") })

        val noStream = AuthorizedCatalogImporter.import(request(permissionToStream = false), flacBytes())
        assertFalse(noStream.accepted)
        assertTrue(noStream.errors.any { it.contains("在线播放") })
    }

    @Test
    fun rejectsUnrecognizableAudioBytes() {
        val result = AuthorizedCatalogImporter.import(request(), ByteArray(16))
        assertFalse(result.accepted)
        assertNull(result.entry)
        assertTrue(result.errors.any { it.contains("音频格式") })
    }

    @Test
    fun testFixtureNeverEntersProductionCatalog() {
        val result = AuthorizedCatalogImporter.import(request(isTestFixture = true), flacBytes())
        assertTrue(result.accepted, result.errors.toString())
        val entry = assertNotNull(result.entry)
        assertEquals(AuthorizedCatalogStatus.DRAFT, entry.status)
        assertFalse(entry.isProductionUsable)
        assertNull(AuthorizedCatalogImporter.toCatalogCandidate(entry))
        assertEquals("[]", AuthorizedCatalogImporter.exportProductionJson(listOf(entry)))
    }

    @Test
    fun rejectsUnverifiedFilesAndFabricatedContact() {
        val noMasterEvidence = AuthorizedCatalogImporter.import(
            request(masterFileEvidence = null),
            flacBytes(),
        )
        assertFalse(noMasterEvidence.accepted)
        assertTrue(noMasterEvidence.errors.any { it.contains("母带文件证据") })

        val shaMismatch = AuthorizedCatalogImporter.import(
            request(
                masterFileEvidence = verifiedMasterEvidence().copy(
                    declaredSha256 = "b".repeat(64),
                    verifiedSha256 = "b".repeat(64),
                ),
            ),
            flacBytes(),
        )
        assertFalse(shaMismatch.accepted)
        assertTrue(shaMismatch.errors.any { it.contains("不一致") })

        val noLicenseEvidence = AuthorizedCatalogImporter.import(
            request(licenseFileEvidence = null),
            flacBytes(),
        )
        assertFalse(noLicenseEvidence.accepted)
        assertTrue(noLicenseEvidence.errors.any { it.contains("授权文件证据") })

        val selfClaimedContact = AuthorizedCatalogImporter.import(
            request(contactRecord = verifiedContactRecord().copy(creatorConfirmed = false)),
            flacBytes(),
        )
        assertFalse(selfClaimedContact.accepted)
        assertTrue(selfClaimedContact.errors.any { it.contains("作者联系") })
    }

    @Test
    fun rejectsUnreviewedEntryAndMissingPermissionEvidence() {
        val unreviewed = AuthorizedCatalogImporter.import(
            request(reviewStatus = AuthorizedCatalogReviewStatus.PENDING_REVIEW),
            flacBytes(),
        )
        assertFalse(unreviewed.accepted)
        assertTrue(unreviewed.errors.any { it.contains("未审核") })

        val missingPermissionEvidence = AuthorizedCatalogImporter.import(
            request(streamPermissionEvidencePath = null),
            flacBytes(),
        )
        assertFalse(missingPermissionEvidence.accepted)
        assertTrue(missingPermissionEvidence.errors.any { it.contains("在线播放许可证据") })
    }

    @Test
    fun revokeSuspendAndTakedownDisablePlaybackImmediately() {
        val entry = assertNotNull(AuthorizedCatalogImporter.import(request(), flacBytes()).entry)
        val suspended = AuthorizedCatalogImporter.suspendEntry(entry, now)
        val revoked = AuthorizedCatalogImporter.revokeEntry(entry, now)
        val takedown = AuthorizedCatalogImporter.takedownEntry(entry, now)
        listOf(suspended, revoked, takedown).forEach { updated ->
            assertFalse(AuthorizedCatalogPolicy.canStream(updated))
            assertNull(AuthorizedCatalogImporter.toCatalogCandidate(updated))
            assertEquals("[]", AuthorizedCatalogImporter.exportProductionJson(listOf(updated)))
        }
    }

    @Test
    fun approvalRequiresReviewerAndCanBeRejected() {
        val entry = assertNotNull(AuthorizedCatalogImporter.import(request(), flacBytes()).entry)
        val anonymous = entry.withApproval(" ", now, AuthorizedCatalogReviewStatus.APPROVED)
        assertFalse(anonymous.isProductionUsable)
        val rejected = AuthorizedCatalogImporter.rejectEntry(entry, "reviewer-02", now)
        assertEquals(AuthorizedCatalogReviewStatus.REJECTED, rejected.reviewStatus)
        assertFalse(AuthorizedCatalogPolicy.canStream(rejected))
    }

    @Test
    fun exportJsonOnlyContainsProductionEntriesAndRoundTrips() {
        val production = assertNotNull(AuthorizedCatalogImporter.import(request(), flacBytes()).entry)
        val fixture = assertNotNull(
            AuthorizedCatalogImporter.import(
                request(isTestFixture = true).copy(catalogId = "orig-0002"),
                flacBytes(),
            ).entry,
        )
        val json = AuthorizedCatalogImporter.exportProductionJson(listOf(production, fixture))
        assertTrue(json.contains("orig-0001"))
        assertFalse(json.contains("orig-0002"))
        val parsed = AuthorizedCatalogImporter.parseEntry(AuthorizedCatalogImporter.exportEntryJson(production))
        assertEquals(production.sha256, parsed?.sha256)
        assertEquals(production.reviewStatus, parsed?.reviewStatus)
    }

    @Test
    fun lossyImportIsNotClaimedAsLossless() {
        val lossy = mp3Bytes()
        val result = AuthorizedCatalogImporter.import(
            request(masterFileEvidence = verifiedMasterEvidence(lossy)),
            lossy,
        )
        assertTrue(result.accepted, result.errors.toString())
        val entry = assertNotNull(result.entry)
        assertEquals(QualityTier.HIGH_BITRATE_LOSSY, entry.quality.qualityTier)
        assertFalse(entry.quality.qualityTier == QualityTier.LOSSLESS_VERIFIED)
    }

    private fun verifiedMasterEvidence(bytes: ByteArray = flacBytes()): AuthorizedFileEvidence {
        val sha256 = LocalAudioFileInspector.sha256Hex(bytes)
        return AuthorizedFileEvidence(
            path = "masters/orig-0001-master.flac",
            exists = true,
            declaredSha256 = sha256,
            verifiedSha256 = sha256,
            verifiedAt = now,
            verificationSource = "internal-file-reader",
        )
    }

    private fun verifiedLicenseEvidence(): AuthorizedFileEvidence = AuthorizedFileEvidence(
        path = "licenses/demo-artist-2026.pdf",
        exists = true,
        declaredSha256 = licenseSha256,
        verifiedSha256 = licenseSha256,
        verifiedAt = now,
        verificationSource = "internal-file-reader",
    )

    private fun verifiedContactRecord(): AuthorContactRecord = AuthorContactRecord(
        contactId = "contact-2026-12-20",
        creatorIdentity = "独立音乐人示例（本人）",
        channel = "author-email",
        contactedAt = "2026-12-20T09:00:00+08:00",
        responseEvidencePath = "evidence/contacts/author-reply.eml",
        consentEvidencePath = "evidence/contacts/author-signed-consent.pdf",
        verifiedBy = "reviewer-01",
        creatorConfirmed = true,
    )

    private fun flacBytes(): ByteArray {
        val bytes = ByteArray(42)
        bytes.putAscii(0, "fLaC")
        bytes[4] = 0x80.toByte()
        bytes[5] = 0
        bytes[6] = 0
        bytes[7] = 34
        val payload = 8
        // K6.23：合法 FLAC STREAMINFO 必须带 16..65535 且 max >= min 的块大小。
        bytes[payload] = 0x10
        bytes[payload + 1] = 0x00
        bytes[payload + 2] = 0x10
        bytes[payload + 3] = 0x00
        val sampleRate = 44_100
        val channels = 2
        val bits = 24
        val totalSamples = 441_000L
        bytes[payload + 10] = ((sampleRate ushr 12) and 0xFF).toByte()
        bytes[payload + 11] = ((sampleRate ushr 4) and 0xFF).toByte()
        bytes[payload + 12] = (((sampleRate and 0x0F) shl 4) or (((channels - 1) and 0x07) shl 1) or (((bits - 1) ushr 4) and 0x01)).toByte()
        bytes[payload + 13] = ((((bits - 1) and 0x0F) shl 4) or ((totalSamples ushr 32) and 0x0F).toInt()).toByte()
        bytes[payload + 14] = ((totalSamples ushr 24) and 0xFF).toByte()
        bytes[payload + 15] = ((totalSamples ushr 16) and 0xFF).toByte()
        bytes[payload + 16] = ((totalSamples ushr 8) and 0xFF).toByte()
        bytes[payload + 17] = (totalSamples and 0xFF).toByte()
        return bytes
    }

    private fun mp3Bytes(): ByteArray {
        val id3 = ByteArray(10 + 100)
        id3.putAscii(0, "ID3")
        id3[9] = 100
        val frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xE0.toByte(), 0x00)
        return id3 + frame + ByteArray(128)
    }

    private fun ByteArray.putAscii(offset: Int, text: String) {
        text.forEachIndexed { index, char -> this[offset + index] = char.code.toByte() }
    }
}
