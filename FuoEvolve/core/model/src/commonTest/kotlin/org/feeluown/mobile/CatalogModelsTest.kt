package org.feeluown.mobile

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CatalogModelsTest {
    @Test
    fun canonicalTrackSerializationKeepsSourceMapping() {
        val track = CanonicalTrack(
            canonicalTrackId = "ct-1",
            title = "晴天",
            artists = listOf(ArtistRef("artist-1", "周杰伦")),
            albumId = "album-1",
            releaseDate = "2003-07-31",
            language = "zh-Hans",
            durationMs = 269_000,
            version = RecordingVersion(emptySet(), "studio"),
            isrc = "CN-A01-03-00001",
            sourceTrackIds = listOf(
                SourceTrackRef("provider-a", "a-1", "来源 A", isFullTrack = true),
                SourceTrackRef("provider-b", "b-1", "来源 B", isFullTrack = true),
            ),
        )
        val json = Json.encodeToString(track)
        val decoded = Json.decodeFromString<CanonicalTrack>(json)
        assertEquals(track, decoded)
        assertEquals(2, decoded.sourceTrackIds.size)
    }

    @Test
    fun unknownRightsNeverUpgradeToPlayableOrDownloadable() {
        val binding = CatalogRightsBinding()
        assertFalse(binding.isPlayAllowed)
        assertFalse(binding.isCacheAllowed)
        assertFalse(binding.isDownloadAllowed)

        val playableOnly = CatalogRightsBinding(
            license = TrackLicense(licenseType = "AUTHORIZED-PLAY", playLicense = true),
            playPermission = RightsPermissionStatus.ALLOWED,
        )
        assertTrue(playableOnly.isPlayAllowed)
        assertFalse(playableOnly.isCacheAllowed)
        assertFalse(playableOnly.isDownloadAllowed)
    }

    @Test
    fun catalogRightsBindingDoesNotInferDownloadFromPlay() {
        val license = TrackLicense(
            licenseType = "CC BY",
            playLicense = true,
            downloadLicense = false,
            personalCopyAllowed = true,
            platformDownloadAllowed = true,
            downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
        )
        val binding = catalogRightsFromLicense(license)
        assertTrue(binding.isPlayAllowed)
        assertFalse(binding.isDownloadAllowed)
    }

    @Test
    fun catalogRightsBindingAllowsDownloadOnlyWhenAllConditionsAreExplicit() {
        val license = TrackLicense(
            licenseType = "AUTHORIZED-DOWNLOAD",
            playLicense = true,
            downloadLicense = true,
            personalCopyAllowed = true,
            platformDownloadAllowed = true,
            downloadPermissionStatus = DownloadPermissionStatus.ALLOWED_PERSONAL,
        )
        val binding = catalogRightsFromLicense(license)
        assertTrue(binding.isDownloadAllowed)
    }

    @Test
    fun testFixtureAuthorizedCatalogNeverEntersProduction() {
        val fixture = authorizedEntry(isTestFixture = true)
        assertFalse(AuthorizedCatalogPolicy.canEnterProduction(fixture))
        assertFalse(AuthorizedCatalogPolicy.canStream(fixture))
        assertFalse(AuthorizedCatalogPolicy.canDownload(fixture))
    }

    @Test
    fun activeAuthorizedCatalogRequiresLicenseDocumentAndMasterPath() {
        val active = authorizedEntry(isTestFixture = false, status = AuthorizedCatalogStatus.ACTIVE)
        assertTrue(AuthorizedCatalogPolicy.canStream(active))
        assertTrue(AuthorizedCatalogPolicy.canCache(active))
        assertTrue(AuthorizedCatalogPolicy.canDownload(active))

        val missingDoc = active.copy(licenseDocumentPath = null)
        assertFalse(AuthorizedCatalogPolicy.canEnterProduction(missingDoc))
        val draft = active.copy(status = AuthorizedCatalogStatus.DRAFT)
        assertFalse(AuthorizedCatalogPolicy.canEnterProduction(draft))
    }

    @Test
    fun revokedCatalogIsTakedownReady() {
        val active = authorizedEntry(isTestFixture = false, status = AuthorizedCatalogStatus.ACTIVE)
        val revoked = active.withStatus(AuthorizedCatalogStatus.REVOKED, "2026-12-21T00:00:00+08:00")
        assertEquals(AuthorizedCatalogStatus.REVOKED, revoked.status)
        assertFalse(AuthorizedCatalogPolicy.canEnterProduction(revoked))
        assertEquals("2026-12-21T00:00:00+08:00", revoked.updatedAt)
    }

    private fun authorizedEntry(
        isTestFixture: Boolean,
        status: AuthorizedCatalogStatus = AuthorizedCatalogStatus.ACTIVE,
    ): AuthorizedCatalogEntry = AuthorizedCatalogEntry(
        catalogId = "test-catalog-1",
        title = "测试原创曲",
        artists = listOf(ArtistRef(name = "测试作者")),
        originalMasterPath = "masters/test-original.wav",
        distributionPath = "distribution/test.flac",
        sha256 = "a".repeat(64),
        quality = QualityEvidence(
            codec = "FLAC",
            container = "FLAC",
            sampleRateHz = 48_000,
            bitDepth = 24,
            masterProvenance = "test-fixture-master",
            verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
        ).classified(),
        rights = CatalogRightsBinding(
            license = TrackLicense(
                licenseType = "TEST-AUTHORIZATION",
                playLicense = true,
                downloadLicense = true,
                personalCopyAllowed = true,
                platformDownloadAllowed = true,
                downloadPermissionStatus = DownloadPermissionStatus.ALLOWED_PERSONAL,
            ),
            playPermission = RightsPermissionStatus.ALLOWED,
            cachePermission = RightsPermissionStatus.ALLOWED,
            downloadPermission = RightsPermissionStatus.ALLOWED,
        ),
        rightsChain = RightsChainEvidence(
            authorIdentity = "测试作者",
            workCopyrightEvidence = "fixture-work-license",
            recordingCopyrightEvidence = "fixture-recording-license",
            performerEvidence = "fixture-performer-consent",
            thirdPartyVoiceBankEvidence = "fixture-no-voice-bank",
            permissionToStream = true,
            permissionToCache = true,
            permissionToDownload = true,
            permissionToTranscode = true,
            validFrom = "2026-01-01",
            validUntil = "2027-01-01",
            withdrawalMechanism = "fixture-takedown",
        ),
        licenseDocumentPath = "licenses/test-license.md",
        licenseDocumentSha256 = "b".repeat(64),
        masterFileEvidence = AuthorizedFileEvidence(
            path = "masters/test-original.wav",
            exists = true,
            declaredSha256 = "a".repeat(64),
            verifiedSha256 = "a".repeat(64),
            verifiedAt = "2026-12-21T00:00:00+08:00",
            verificationSource = "fixture-file-reader",
        ),
        licenseFileEvidence = AuthorizedFileEvidence(
            path = "licenses/test-license.md",
            exists = true,
            declaredSha256 = "b".repeat(64),
            verifiedSha256 = "b".repeat(64),
            verifiedAt = "2026-12-21T00:00:00+08:00",
            verificationSource = "fixture-file-reader",
        ),
        contactRecord = AuthorContactRecord(
            contactId = "fixture-contact",
            creatorIdentity = "测试作者",
            channel = "fixture-channel",
            contactedAt = "2026-12-20T00:00:00+08:00",
            responseEvidencePath = "fixtures/response.eml",
            consentEvidencePath = "fixtures/consent.pdf",
            verifiedBy = "fixture-reviewer",
            creatorConfirmed = true,
        ),
        reviewStatus = AuthorizedCatalogReviewStatus.APPROVED,
        reviewedBy = "fixture-reviewer",
        reviewedAt = "2026-12-21T00:00:00+08:00",
        status = status,
        isTestFixture = isTestFixture,
    )
}
