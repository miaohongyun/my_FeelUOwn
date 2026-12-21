package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalLibraryModelsTest {
    @Test
    fun exactDuplicatesDetectedButNeverAutoDeleted() {
        val a = asset("a", "hash-1", 1000, "晴天", "周杰伦", "叶惠美", 269_000)
        val b = asset("b", "hash-1", 1000, "晴天", "周杰伦", "叶惠美", 269_000)
        val groups = LocalLibraryDuplicateDetector.exactDuplicates(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(LocalDuplicateRelation.EXACT_DUPLICATE, groups.single().relation)
        assertEquals(listOf("b"), groups.single().relatedTrackIds)
        assertFalse(groups.single().canAutoDelete)
    }

    @Test
    fun sameRecordingDifferentFormatIsOnlyCandidateGroup() {
        val mp3 = asset("mp3", "hash-mp3", 5_000_000, "晴天", "周杰伦", "叶惠美", 269_000,
            QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320))
        val flac = asset("flac", "hash-flac", 30_000_000, "晴天", "周杰伦", "叶惠美", 269_000,
            QualityEvidence(codec = "FLAC", container = "FLAC", sampleRateHz = 44_100, bitDepth = 16))
        val groups = LocalLibraryDuplicateDetector.sameRecordingCandidates(listOf(mp3, flac))
        assertEquals(1, groups.size)
        assertEquals(LocalDuplicateRelation.SAME_RECORDING_DIFFERENT_FORMAT, groups.single().relation)
        assertFalse(groups.single().canAutoDelete)
    }

    @Test
    fun differentRecordingsAreNotGrouped() {
        val studio = asset("studio", "hash-1", 1000, "晴天", "周杰伦", "叶惠美", 269_000)
        val live = asset("live", "hash-2", 1000, "晴天 Live", "周杰伦", "演唱会", 270_000)
        assertTrue(LocalLibraryDuplicateDetector.sameRecordingCandidates(listOf(studio, live)).isEmpty())
    }

    @Test
    fun localOnlineMatchDoesNotSwitchByDefault() {
        val local = asset("local-1", "hash-1", 5_000_000, "晴天", "周杰伦", "叶惠美", 269_000,
            QualityEvidence(codec = "FLAC", container = "FLAC", sampleRateHz = 44_100, bitDepth = 16))
        val onlineCandidate = CatalogTrackCandidate(
            title = "晴天",
            artists = listOf(ArtistRef(name = "周杰伦")),
            album = "叶惠美",
            durationMs = 269_000,
            source = SourceTrackRef(providerId = "provider-a", trackId = "1", isFullTrack = true),
            capability = SourceCapabilityDeclaration(
                providerId = "provider-a",
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            rights = CatalogRightsBinding(
                license = TrackLicense(licenseType = "TEST", playLicense = true),
                playPermission = RightsPermissionStatus.ALLOWED,
            ),
            quality = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320),
        )
        val online = CatalogSearchMerger.merge("晴天", listOf(onlineCandidate)).tracks.single()
        val matches = LocalOnlineMatcher.findMatches(local, listOf(online))
        assertEquals(1, matches.size)
        assertEquals(RecordingMatchStatus.SAME_RECORDING, matches.single().matchStatus)
        assertFalse(matches.single().defaultSwitchToOnline)
    }

    @Test
    fun backupRoundTripDoesNotContainAudioBytes() {
        val backup = LocalLibraryBackup(
            createdAt = "2026-12-21T00:00:00+08:00",
            playlists = listOf(LocalPlaylistBackup("p1", "我的歌单", listOf("local:1", "provider:2"))),
            favoriteTrackIds = listOf("local:1"),
            metadataOverrides = mapOf("file:///music/a.flac" to LocalTrackMetadata("晴天", "周杰伦", "叶惠美")),
            lyricPreferences = mapOf("local:1" to "zh-Hans"),
            localFileLinks = mapOf("local:1" to "file:///music/a.flac"),
        )
        val encoded = LocalLibraryBackupCodec.encode(backup)
        val decoded = LocalLibraryBackupCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(backup, decoded)
        assertFalse(decoded.copiesAudioFiles)
        assertFalse(encoded.contains("audioBytes"))
    }

    @Test
    fun backupDecodeRejectsMalformedPayload() {
        assertEquals(null, LocalLibraryBackupCodec.decode("not-json"))
    }

    private fun asset(
        id: String,
        sha256: String,
        size: Long,
        title: String,
        artists: String,
        album: String,
        durationMs: Long,
        quality: QualityEvidence = QualityEvidence(codec = "MP3", container = "MPEG_AUDIO", bitrateKbps = 320),
    ): LocalAudioAsset = LocalAudioAsset(
        trackId = id,
        uri = "file:///music/$id.mp3",
        fileName = "$id.mp3",
        fileSizeBytes = size,
        sha256 = sha256,
        quality = quality,
        title = title,
        artists = artists,
        album = album,
        durationMs = durationMs,
    )
}
