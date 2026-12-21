package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalAudioInspectionHardeningTest {
    @Test
    fun streamingSha256MatchesKnownVectorsAndOneShot() {
        val abc = "abc".encodeToByteArray()
        val digest = StreamingSha256()
        digest.update(abc, 0, 1)
        digest.update(abc, 1, 1)
        digest.update(abc, 2, 1)
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            digest.finishHex(),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            LocalAudioFileInspector.sha256Hex(ByteArray(0)),
        )

        val payload = ByteArray(200) { (it * 7).toByte() }
        val streaming = StreamingSha256()
        var offset = 0
        while (offset < payload.size) {
            val length = minOf(13, payload.size - offset)
            streaming.update(payload, offset, length)
            offset += length
        }
        assertEquals(LocalAudioFileInspector.sha256Hex(payload), streaming.finishHex())
    }

    @Test
    fun inspectFromStreamKeepsRealHashAndUnknownQualityWhenHeaderUnrecognized() {
        val asset = LocalAudioFileInspector.inspectFromStream(
            headerBytes = byteArrayOf(1, 2, 3),
            fileSizeBytes = 3L,
            sha256 = "real-hash",
            trackId = "local:unknown",
            uri = "file:///music/unknown.bin",
            title = "未知",
        )

        assertEquals("real-hash", asset.sha256)
        assertEquals(3L, asset.fileSizeBytes)
        assertEquals(QualityTier.UNKNOWN, asset.quality.qualityTier)
        assertEquals(QualityVerificationMethod.UNKNOWN, asset.quality.verificationMethod)
    }

    @Test
    fun inspectFromStreamClassifiesRecognizedHeaderAndUsesKnownDuration() {
        val header = ByteArray(10 + 100 + 4 + 128)
        header.putAscii(0, "ID3")
        header[3] = 4
        header[9] = 100
        header[110] = 0xFF.toByte()
        header[111] = 0xFB.toByte()
        header[112] = 0xE0.toByte()
        header[113] = 0x00

        val asset = LocalAudioFileInspector.inspectFromStream(
            headerBytes = header,
            fileSizeBytes = 9_000_000L,
            sha256 = "mp3-hash",
            trackId = "local:mp3",
            uri = "file:///music/song.mp3",
            title = "歌曲",
            durationMs = 210_000L,
        )

        assertEquals("MP3", asset.quality.codec)
        assertEquals(QualityTier.HIGH_BITRATE_LOSSY, asset.quality.qualityTier)
        assertEquals(210_000L, asset.durationMs)
        assertEquals("mp3-hash", asset.sha256)
    }

    @Test
    fun metadataCodecRoundTripsQualityAndIgnoresLegacyMissingFields() {
        val quality = QualityEvidence(
            codec = "FLAC",
            container = "FLAC",
            sampleRateHz = 48_000,
            bitDepth = 24,
            fileSizeBytes = 123L,
            sha256 = "abc",
            verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
        ).classified()
        val encoded = LocalTrackMetadataCodec.encodeQuality(quality)
        assertNotNull(encoded)
        assertEquals(quality, LocalTrackMetadataCodec.decodeQuality(encoded))
        assertNull(LocalTrackMetadataCodec.decodeQuality(null))
        assertNull(LocalTrackMetadataCodec.decodeQuality("not json"))
        assertNull(LocalTrackMetadataCodec.decodeFileSize("0"))
        assertEquals(1024L, LocalTrackMetadataCodec.decodeFileSize("1024"))

        val track = MusicTrack(
            id = "local:1",
            title = "歌曲",
            artists = "歌手",
            album = "专辑",
            source = "local",
            sourceType = TrackSourceType.LocalMediaStore,
        )
        val asset = LocalAudioAsset(
            trackId = track.id,
            uri = "file:///music/song.flac",
            fileSizeBytes = 1024L,
            sha256 = "real",
            quality = quality,
        )
        val enhanced = LocalLibraryEnhancer.trackWithInspection(track, asset)
        assertEquals(quality, enhanced.quality)
        assertEquals("real", enhanced.sha256)
        assertEquals(1024L, enhanced.fileSizeBytes)
        assertTrue(enhanced.title == track.title)
    }

    private fun ByteArray.putAscii(offset: Int, value: String) {
        value.forEachIndexed { index, char -> this[offset + index] = char.code.toByte() }
    }
}
