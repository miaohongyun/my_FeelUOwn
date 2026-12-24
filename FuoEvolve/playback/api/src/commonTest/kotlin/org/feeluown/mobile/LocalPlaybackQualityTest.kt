package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalPlaybackQualityTest {
    @Test
    fun validFlacStreamInfoShowsShqWithContainerEvidence() {
        val detected = AudioFileQualityParser.detect(validFlacHeader())
        assertNotNull(detected)
        val evidence = AudioFileQualityParser.toQualityEvidence(detected, fileSizeBytes = 42L, sha256 = "hash")
        assertEquals("SHQ", LocalPlaybackQuality.label(evidence))
        val profile = assertNotNull(LocalPlaybackQuality.profile(evidence))
        assertEquals(AudioQualityTier.Lossless, profile.tier)
        assertEquals(AudioQualityEvidence.ContainerVerified, profile.evidence)
        assertTrue(profile.hasVerifiedLosslessEvidence)
        assertEquals(24, profile.bitsPerSample)
        assertEquals(44_100, profile.sampleRateHz)
        assertEquals("FLAC", profile.codec)
    }

    @Test
    fun extensionOnlyLosslessClaimIsUnverifiedAndNeverShq() {
        // 仅扩展名/来源声称 flac：没有任何容器头证据。
        val claim = QualityEvidence(
            codec = "FLAC",
            container = "FLAC",
            verificationMethod = QualityVerificationMethod.DECLARED,
        ).classified()
        assertEquals("未验证", LocalPlaybackQuality.label(claim))
        val profile = assertNotNull(LocalPlaybackQuality.profile(claim))
        assertEquals("未验证", profile.displayLabel())
        assertTrue(!profile.hasVerifiedLosslessEvidence)
        // 完全未知的头部也显示未验证，而不是 SHQ。
        val unknown = QualityEvidence(
            verificationMethod = QualityVerificationMethod.UNKNOWN,
            qualityTier = QualityTier.UNKNOWN,
        ).classified()
        assertEquals("未验证", LocalPlaybackQuality.label(unknown))
        assertNull(LocalPlaybackQuality.label(null))
    }

    @Test
    fun renamedMp3HeaderIsClassifiedByRealHeaderNotExtension() {
        // 0xFF 0xFB 0xE0：MPEG1 Layer III、320 kbps、44.1 kHz。
        val mp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xE0.toByte(), 0x00) + ByteArray(200)
        val detected = AudioFileQualityParser.detect(mp3)
        assertNotNull(detected)
        assertEquals("MP3", detected.codec)
        assertTrue(!detected.isLossless)
        val evidence = AudioFileQualityParser.toQualityEvidence(detected)
        assertEquals("HQ", LocalPlaybackQuality.label(evidence))
        assertTrue(LocalPlaybackQuality.label(evidence) != "SHQ")
        // 截断/伪造的 fLaC 头不会被解析为 FLAC。
        val fakeFlac = "fLaC".encodeToByteArray() + ByteArray(38)
        assertNull(AudioFileQualityParser.detect(fakeFlac))
    }

    private fun validFlacHeader(): ByteArray {
        val bytes = ByteArray(42)
        "fLaC".forEachIndexed { index, char -> bytes[index] = char.code.toByte() }
        bytes[4] = 0x80.toByte()
        bytes[7] = 34
        val payload = 8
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
}
