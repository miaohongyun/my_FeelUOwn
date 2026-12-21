package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalLibraryEnhancementTest {
    @Test
    fun localAssetKeepsUnknownQualityUnlessInspected() {
        val track = localTrack("local:1", "晴天", "周杰伦", "叶惠美")
        val asset = LocalLibraryEnhancer.toAudioAsset(track)
        assertEquals(track.id, asset.trackId)
        assertEquals(QualityTier.UNKNOWN, asset.quality.qualityTier)
        assertEquals("", asset.sha256)
    }

    @Test
    fun inspectTrackParsesWavQualityAndSha256() {
        val track = localTrack("local:2", "本地示例", "示例歌手", "示例专辑")
        val asset = assertNotNull(LocalLibraryEnhancer.inspectTrack(track, wavBytes(), fileName = "demo.wav"))
        assertEquals(64, asset.sha256.length)
        assertEquals("PCM", asset.quality.codec)
        assertEquals(44_100, asset.quality.sampleRateHz)
        assertEquals(QualityTier.LOSSLESS_FORMAT_ONLY, asset.quality.qualityTier)
        assertEquals(1_000L, asset.durationMs)
    }

    @Test
    fun analyzeProducesExactDuplicateAndNeverAutoDeletes() {
        val quality = QualityEvidence(codec = "FLAC", container = "FLAC", verificationMethod = QualityVerificationMethod.CONTAINER_HEADER)
        val first = LocalAudioAsset(trackId = "a", uri = "file:///a.flac", sha256 = "abc", fileSizeBytes = 100, quality = quality, title = "晴天", artists = "周杰伦")
        val second = LocalAudioAsset(trackId = "b", uri = "file:///b.flac", sha256 = "abc", fileSizeBytes = 100, quality = quality, title = "晴天", artists = "周杰伦")
        val report = LocalLibraryEnhancer.analyze(listOf(first, second))
        assertTrue(report.duplicateGroups.any { it.relation == LocalDuplicateRelation.EXACT_DUPLICATE })
        assertTrue(report.duplicateGroups.all { !it.canAutoDelete })
        assertFalse(report.autoDeleteEnabled)
    }

    @Test
    fun onlineMatchesDefaultToNotSwitching() {
        val local = LocalAudioAsset(
            trackId = "local:1",
            uri = "file:///music/qingtian.mp3",
            sha256 = "x",
            quality = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320, verificationMethod = QualityVerificationMethod.CONTAINER_HEADER).classified(),
            title = "晴天",
            artists = "周杰伦",
            album = "叶惠美",
            durationMs = 269_000L,
        )
        val online = MergedCatalogTrack(
            canonicalTrackId = "ct-1",
            title = "晴天",
            artists = listOf(ArtistRef(name = "周杰伦")),
            album = "叶惠美",
            sources = listOf(onlineCandidate("晴天", "周杰伦", "叶惠美")),
            hasAuthorizedPlayback = true,
        )
        val report = LocalLibraryEnhancer.analyze(listOf(local), listOf(online))
        assertFalse(report.autoSwitchToOnlineEnabled)
        val match = assertNotNull(report.onlineMatches.firstOrNull())
        assertEquals("local:1", match.localTrackId)
        assertEquals("ct-1", match.onlineCanonicalTrackId)
        assertFalse(match.defaultSwitchToOnline)
        assertTrue(match.onlineQualities.isNotEmpty())
    }

    @Test
    fun backupRoundTripDoesNotCopyAudioFilesAndExistingOverridesWin() {
        val backup = LocalLibraryEnhancer.buildBackup(
            createdAt = "2026-12-21T10:00:00+08:00",
            playlists = listOf(LocalPlaylistBackup(id = "p1", name = "我的歌单", trackIds = listOf("local:1"))),
            favoriteTrackIds = listOf("local:1"),
            metadataOverrides = mapOf("file:///a.mp3" to LocalTrackMetadata("旧标题", "歌手", "专辑")),
            lyricPreferences = mapOf("file:///a.mp3" to "zh"),
            localFileLinks = mapOf("local:1" to "file:///a.mp3"),
        )
        assertFalse(backup.copiesAudioFiles)
        val payload = LocalLibraryBackupCodec.encode(backup)
        val restored = assertNotNull(
            LocalLibraryEnhancer.restoreBackup(
                payload,
                existingMetadataOverrides = mapOf("file:///a.mp3" to LocalTrackMetadata("新标题", "歌手", "专辑")),
                existingLyricPreferences = mapOf("file:///a.mp3" to "en"),
            ),
        )
        assertEquals(listOf("p1"), restored.playlists.map { it.id })
        assertEquals("新标题", restored.metadataOverrides["file:///a.mp3"]?.title)
        assertEquals("en", restored.lyricPreferences["file:///a.mp3"])
        assertEquals("file:///a.mp3", restored.localFileLinks["local:1"])
    }

    @Test
    fun backupClaimingToCopyAudioFilesIsRejected() {
        val payload = """{"version":1,"createdAt":"2026-12-21T10:00:00+08:00","copiesAudioFiles":true}"""
        assertNull(LocalLibraryEnhancer.restoreBackup(payload))
        assertNull(LocalLibraryEnhancer.restoreBackup("not-json"))
    }

    private fun localTrack(id: String, title: String, artists: String, album: String): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = "local",
        sourceType = TrackSourceType.LocalMediaStore,
        localUri = "file:///music/$id",
    )

    private fun onlineCandidate(title: String, artist: String, album: String): CatalogTrackCandidate {
        val license = TrackLicense(licenseType = "CC0", playLicense = true, licenseSource = "test")
        return CatalogTrackCandidate(
            title = title,
            artists = listOf(ArtistRef(name = artist)),
            album = album,
            durationMs = 269_000L,
            source = SourceTrackRef(providerId = "provider-a", trackId = "a1", isFullTrack = true),
            capability = SourceCapabilityDeclaration(
                providerId = "provider-a",
                canSearch = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            quality = QualityEvidence(codec = "FLAC", container = "FLAC", verificationMethod = QualityVerificationMethod.CONTAINER_HEADER).classified(),
            rights = catalogRightsFromLicense(license),
            trustTier = SourceTrustTier.AUTHORIZED_ONLINE,
        )
    }

    private fun wavBytes(): ByteArray {
        val dataSize = 176_400
        val bytes = ByteArray(44 + dataSize)
        bytes.putAscii(0, "RIFF")
        bytes.putU32le(4, (36 + dataSize).toLong())
        bytes.putAscii(8, "WAVE")
        bytes.putAscii(12, "fmt ")
        bytes.putU32le(16, 16)
        bytes.putU16le(20, 1)
        bytes.putU16le(22, 2)
        bytes.putU32le(24, 44_100)
        bytes.putU32le(28, 176_400)
        bytes.putU16le(32, 4)
        bytes.putU16le(34, 16)
        bytes.putAscii(36, "data")
        bytes.putU32le(40, dataSize.toLong())
        return bytes
    }

    private fun ByteArray.putAscii(offset: Int, text: String) {
        text.forEachIndexed { index, char -> this[offset + index] = char.code.toByte() }
    }

    private fun ByteArray.putU16le(offset: Int, value: Int) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun ByteArray.putU32le(offset: Int, value: Long) {
        this[offset] = (value and 0xFF).toByte()
        this[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        this[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        this[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
