package org.feeluown.mobile

import kotlin.time.measureTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class K614ProductionIntegrationTest {
    @Test
    fun allOfficialPlatformsRemainPreparedWithoutProductionAdapters() {
        val platforms = OfficialPlatformPartnershipRegistry.K613_BASELINE
        assertEquals(listOf("qqmusic", "kugou", "netease", "migu"), platforms.map { it.platformId })
        platforms.forEach { platform ->
            assertEquals(OfficialPlatformPartnershipStatus.APPLICATION_PREPARED, platform.status)
            assertFalse(platform.contacted)
            assertFalse(platform.submitted)
            assertNull(platform.receipt)
            assertFalse(platform.sdkAdapterReady)
            assertFalse(platform.canCreateProductionAdapter)
            assertTrue(platform.materials.isNotEmpty())
        }
        assertTrue(OfficialPlatformPartnershipRegistry.productionReadyPlatformIds().isEmpty())
    }

    @Test
    fun officialAdapterRequiresRealGrantAndReceiptNotJustPreparedStatus() {
        val prepared = OfficialPlatformPartnershipRegistry.K613_BASELINE.first()
        val submitted = prepared.copy(
            status = OfficialPlatformPartnershipStatus.APPLICATION_SUBMITTED,
            submitted = true,
            receipt = "receipt-001",
            sdkAdapterReady = true,
        )
        assertFalse(submitted.canCreateProductionAdapter)

        val granted = submitted.copy(status = OfficialPlatformPartnershipStatus.SANDBOX_GRANTED)
        assertTrue(granted.canCreateProductionAdapter)
        assertFalse(UnavailableOfficialPlatformSdkAdapter(granted).canCreateProductionProvider())

        val noReceipt = granted.copy(receipt = null)
        assertFalse(noReceipt.canCreateProductionAdapter)
        assertNotNull(OfficialPlatformPartnershipRegistry.adapterFor("qqmusic"))
        assertNull(OfficialPlatformPartnershipRegistry.adapterFor("unknown-platform"))
    }

    @Test
    fun catalogMergeHandlesFiveHundredCrossSourceCandidates() {
        val candidates = (0 until 500).map { index -> candidate(index) }
        val elapsed = measureTime {
            repeat(3) {
                val result = CatalogSearchMerger.merge("歌曲", candidates)
                assertTrue(result.tracks.isNotEmpty())
                assertTrue(result.tracks.size <= candidates.size)
            }
        }
        println("K6.14 catalog merge: 500 candidates x 3 = ${elapsed.inWholeMilliseconds}ms")
        assertTrue(
            elapsed.inWholeMilliseconds < 20_000L,
            "3 轮 500 候选合并耗时 ${elapsed.inWholeMilliseconds}ms，超过 20s 上限",
        )
    }

    @Test
    fun streamingSha256HandlesEightMegabytesInChunks() {
        val payload = ByteArray(8 * 1024 * 1024) { (it % 251).toByte() }
        val digest = StreamingSha256()
        val elapsed = measureTime {
            var offset = 0
            while (offset < payload.size) {
                val length = minOf(64 * 1024, payload.size - offset)
                digest.update(payload, offset, length)
                offset += length
            }
        }
        assertEquals(LocalAudioFileInspector.sha256Hex(payload), digest.finishHex())
        println("K6.14 streaming SHA-256: 8MB = ${elapsed.inWholeMilliseconds}ms")
        assertTrue(
            elapsed.inWholeMilliseconds < 10_000L,
            "8MB 流式 SHA-256 耗时 ${elapsed.inWholeMilliseconds}ms，超过 10s 上限",
        )
    }

    private fun candidate(index: Int): CatalogTrackCandidate {
        val id = "track-$index"
        val provider = "provider-${index % 4}"
        val license = TrackLicense(
            licenseType = "TEST-OPEN",
            licenseUrl = "https://example.invalid/license",
            playLicense = true,
            licenseVerifiedAt = "2026-12-21",
        )
        return CatalogTrackCandidate(
            title = "歌曲 $index",
            artists = listOf(ArtistRef(name = "歌手 ${index % 20}")),
            album = "专辑 ${index % 50}",
            durationMs = 200_000L + (index % 30) * 1_000L,
            source = SourceTrackRef(providerId = provider, trackId = id),
            capability = SourceCapabilityDeclaration(
                providerId = provider,
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            rights = catalogRightsFromLicense(license),
            providerOrder = index % 4,
        )
    }
}
