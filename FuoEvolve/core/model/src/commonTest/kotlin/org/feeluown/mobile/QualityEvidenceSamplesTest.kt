package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QualityEvidenceSamplesTest {
    @Test
    fun twentyQualityEvidenceSamples() {
        val cases = listOf(
            evidence("FLAC", "FLAC", null, QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("FLAC", "FLAC", "author_original_master", QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_VERIFIED),
            evidence("FLAC", "FLAC", "author_original_master", QualityVerificationMethod.DECLARED, expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("FLAC", "FLAC", "author_original_master", QualityVerificationMethod.CONTAINER_HEADER, transcode = listOf("mp3 -> flac"), expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("ALAC", "M4A", null, QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("PCM", "WAV", null, QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("PCM", "WAV", "studio_master", QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_VERIFIED),
            evidence("MP3", "MPEG_AUDIO", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 320, expected = QualityTier.HIGH_BITRATE_LOSSY),
            evidence("MP3", "MPEG_AUDIO", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 256, expected = QualityTier.HIGH_BITRATE_LOSSY),
            evidence("MP3", "MPEG_AUDIO", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 255, expected = QualityTier.STANDARD_AUDIO),
            evidence("AAC", "M4A", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 192, expected = QualityTier.STANDARD_AUDIO),
            evidence("AAC", "ADTS", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 64, expected = QualityTier.STANDARD_AUDIO),
            evidence("AAC", "ADTS", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 63, expected = QualityTier.UNKNOWN),
            evidence("VORBIS", "OGG", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 128, expected = QualityTier.STANDARD_AUDIO),
            evidence("VORBIS", "OGG", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = 320, expected = QualityTier.HIGH_BITRATE_LOSSY),
            evidence("OPUS", "OGG", null, QualityVerificationMethod.CONTAINER_HEADER, bitrate = null, expected = QualityTier.UNKNOWN),
            evidence("UNKNOWN", "UNKNOWN", null, QualityVerificationMethod.UNKNOWN, bitrate = null, expected = QualityTier.UNKNOWN),
            evidence("FLAC", null, null, QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("FLAC", "FLAC", "unknown", QualityVerificationMethod.CONTAINER_HEADER, expected = QualityTier.LOSSLESS_FORMAT_ONLY),
            evidence("MP3", "MPEG_AUDIO", null, QualityVerificationMethod.DECODER_REPORT, bitrate = 320, expected = QualityTier.HIGH_BITRATE_LOSSY),
        )
        assertEquals(20, cases.size)
        cases.forEachIndexed { index, case ->
            val actual = classifyQualityTier(case.first)
            assertEquals(case.second, actual, "quality sample ${index + 1}")
            assertEquals(case.second, case.first.classified().qualityTier, "quality sample ${index + 1} classified()")
        }
        assertTrue(qualitySortScore(cases[1].first) > qualitySortScore(cases[0].first))
        assertTrue(qualitySortScore(cases[0].first) > qualitySortScore(cases[7].first))
    }

    private fun evidence(
        codec: String?,
        container: String?,
        provenance: String?,
        method: QualityVerificationMethod,
        bitrate: Int? = null,
        transcode: List<String> = emptyList(),
        expected: QualityTier,
    ): Pair<QualityEvidence, QualityTier> = QualityEvidence(
        codec = codec,
        container = container,
        bitrateKbps = bitrate,
        masterProvenance = provenance,
        transcodeHistory = transcode,
        verificationMethod = method,
    ) to expected
}
