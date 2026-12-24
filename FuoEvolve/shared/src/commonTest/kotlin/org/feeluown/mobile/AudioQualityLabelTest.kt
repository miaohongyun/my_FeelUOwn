package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AudioQualityLabelTest {
    @Test
    fun keepsProviderQualityTiers() {
        assertEquals("LQ", normalizedAudioQualityLabel("lq", null))
        assertEquals("SQ", normalizedAudioQualityLabel("sq", null))
        assertEquals("HQ", normalizedAudioQualityLabel("HQ", null))
        assertEquals("SHQ", normalizedAudioQualityLabel("shq", null))
    }

    @Test
    fun usesProviderCodecAwareQualityBeforeBitrate() {
        assertEquals("LQ", normalizedAudioQualityLabel("AUDIO_QUALITY_LOW", AudioFormatInfo(averageBitrate = 96_000)))
        assertEquals("SQ", normalizedAudioQualityLabel("AUDIO_QUALITY_MEDIUM", AudioFormatInfo(averageBitrate = 128_000)))
        assertEquals("HQ", normalizedAudioQualityLabel("AUDIO_QUALITY_HIGH", AudioFormatInfo(averageBitrate = 192_000)))
        assertEquals("LQ", normalizedAudioQualityLabel("AUDIO_QUALITY_ULTRALOW", null))
    }

    @Test
    fun classifiesLosslessFormatsAsShq() {
        // K6.22-J：仅 Provider 字符串声明 flac 未经验证时显示「未验证」；
        // 播放器输入格式回调（AudioFormatInfo）确认无损格式时才显示 SHQ。
        assertEquals("未验证", normalizedAudioQualityLabel("flac", null))
        assertEquals("SHQ", normalizedAudioQualityLabel(null, AudioFormatInfo(format = "audio/flac")))
        assertEquals("SHQ", normalizedAudioQualityLabel("hq", AudioFormatInfo(codec = "alac")))
    }

    @Test
    fun unverifiedLosslessCandidatesNeverShowShq() {
        assertEquals("未验证", normalizedAudioQualityLabel("FLAC 候选 · 完整校验中", null))
        assertEquals(
            "未验证",
            normalizedAudioQualityLabel(
                rawQuality = "lossless",
                formatInfo = AudioFormatInfo(format = "audio/mp4", codec = "mp4a.40.2"),
            ),
        )
    }

    @Test
    fun keepsUnverifiedLabelAndRecognizesAiffStreamFormats() {
        // 本地容器头未证实（或扩展名伪装）时上游给出「未验证」，归一化后不得被丢弃。
        assertEquals("未验证", normalizedAudioQualityLabel("未验证", null))
        assertEquals("SHQ", normalizedAudioQualityLabel("未验证", AudioFormatInfo(format = "audio/flac")))
        assertEquals("SHQ", normalizedAudioQualityLabel(null, AudioFormatInfo(format = "audio/x-aiff")))
        assertEquals("SHQ", normalizedAudioQualityLabel(null, AudioFormatInfo(codec = "pcm_s24be")))
    }

    @Test
    fun classifiesLossyBitrateUsingCommonTiers() {
        assertEquals("LQ", audioQualityLabelForBitrate(128_000))
        assertEquals("SQ", audioQualityLabelForBitrate(128_001))
        assertEquals("SQ", audioQualityLabelForBitrate(192_000))
        assertEquals("SQ", audioQualityLabelForBitrate(255_999))
        assertEquals("HQ", audioQualityLabelForBitrate(256_000))
        assertEquals("HQ", audioQualityLabelForBitrate(320_000))
    }

    @Test
    fun usesActualBitrateForCodecOnlyProviderValues() {
        assertEquals("LQ", normalizedAudioQualityLabel("mp3", AudioFormatInfo(averageBitrate = 128_000)))
        assertEquals("SQ", normalizedAudioQualityLabel("mp3", AudioFormatInfo(averageBitrate = 192_000)))
        assertEquals("HQ", normalizedAudioQualityLabel("mp3", AudioFormatInfo(averageBitrate = 320_000)))
    }

    @Test
    fun supportsNumericProviderBitrateAndHidesCodecOnlyValues() {
        assertEquals("SQ", normalizedAudioQualityLabel("192000", null))
        assertEquals("HQ", normalizedAudioQualityLabel("320000", null))
        assertNull(normalizedAudioQualityLabel("mp3", null))
        assertNull(normalizedAudioQualityLabel("m4a", null))
        assertNull(normalizedAudioQualityLabel(null, AudioFormatInfo(format = "audio/mpeg")))
    }

    @Test
    fun structuredProfileOverridesStringSniffing() {
        // K6.22-J：默认 evidence 为 ProviderDeclared，未验证无损只显示「未验证」。
        assertEquals(
            "未验证",
            normalizedAudioQualityLabel(
                rawQuality = "hq",
                formatInfo = null,
                profile = AudioQualityProfile(tier = AudioQualityTier.Lossless, isLossless = true),
            ),
        )
        assertEquals(
            "LQ",
            normalizedAudioQualityLabel(
                rawQuality = "shq",
                formatInfo = null,
                profile = AudioQualityProfile(tier = AudioQualityTier.Low),
            ),
        )
        assertEquals(
            "未验证",
            normalizedAudioQualityLabel(
                rawQuality = null,
                formatInfo = null,
                profile = AudioQualityProfile(isLossless = true),
            ),
        )
        // 有容器/频谱/播放器证据时正常显示 SHQ。
        assertEquals(
            "SHQ",
            normalizedAudioQualityLabel(
                rawQuality = null,
                formatInfo = null,
                profile = AudioQualityProfile(
                    tier = AudioQualityTier.Lossless,
                    isLossless = true,
                    evidence = AudioQualityEvidence.SpectralVerified,
                ),
            ),
        )
    }
}
