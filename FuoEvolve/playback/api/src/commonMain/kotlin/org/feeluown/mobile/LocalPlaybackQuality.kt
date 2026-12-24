package org.feeluown.mobile

/**
 * 本地文件容器头证据到播放层音质标签/结构化档案的映射。
 *
 * 规则（K6.23）：
 * - 只有容器头（或解码器/频谱/指纹）真实解析出无损编码/容器时才允许展示 SHQ；
 * - 仅扩展名或来源声称无损（DECLARED/UNKNOWN）仍展示「未验证」；
 * - 无法识别文件头（UNKNOWN 且无编码/码率）时展示「未验证」，不冒充任何档位；
 * - 有损格式按容器头码率映射 HQ/SQ/LQ，绝不凭扩展名推断。
 *
 * 本对象不产生 `LOSSLESS_VERIFIED` 或 `DEVICE_OUTPUT_VERIFIED` 结论：容器头只证明
 * 文件容器/编码事实，不代表母带来源，也不代表设备实际出声。
 */
object LocalPlaybackQuality {
    private const val UNVERIFIED_LABEL = "未验证"

    private fun isVerifiedMethod(method: QualityVerificationMethod): Boolean = when (method) {
        QualityVerificationMethod.CONTAINER_HEADER,
        QualityVerificationMethod.DECODER_REPORT,
        QualityVerificationMethod.SPECTRAL_ANALYSIS,
        QualityVerificationMethod.FINGERPRINT,
        -> true

        QualityVerificationMethod.DECLARED,
        QualityVerificationMethod.UNKNOWN,
        -> false
    }

    private fun evidenceOf(method: QualityVerificationMethod): AudioQualityEvidence = when (method) {
        QualityVerificationMethod.CONTAINER_HEADER -> AudioQualityEvidence.ContainerVerified
        QualityVerificationMethod.DECODER_REPORT -> AudioQualityEvidence.PlaybackEngine
        QualityVerificationMethod.SPECTRAL_ANALYSIS,
        QualityVerificationMethod.FINGERPRINT,
        -> AudioQualityEvidence.SpectralVerified

        QualityVerificationMethod.DECLARED,
        QualityVerificationMethod.UNKNOWN,
        -> AudioQualityEvidence.ProviderDeclared
    }

    /** 返回播放器角标应展示的音质标签；null 表示没有足够信息展示角标。 */
    fun label(quality: QualityEvidence?): String? {
        if (quality == null) return null
        val lossless = isLosslessAudioCodec(quality.codec, quality.container)
        val verified = isVerifiedMethod(quality.verificationMethod)
        if (lossless) {
            return if (verified) AudioQualityTier.Lossless.shortLabel else UNVERIFIED_LABEL
        }
        val bitrate = quality.bitrateKbps?.takeIf { it > 0 }
        if (bitrate != null) {
            return AudioQualityTier.fromBitrateKbps(bitrate)?.shortLabel
        }
        // 文件头无法识别（无编码、无容器、无码率）：明确显示未验证，不显示 SHQ/HQ。
        return if (quality.codec.isNullOrBlank() && quality.container.isNullOrBlank()) {
            UNVERIFIED_LABEL
        } else {
            null
        }
    }

    /** 返回结构化音质档案，供播放器详情/Android 引擎归一化使用。 */
    fun profile(quality: QualityEvidence?): AudioQualityProfile? {
        if (quality == null) return null
        val lossless = isLosslessAudioCodec(quality.codec, quality.container)
        val verified = isVerifiedMethod(quality.verificationMethod)
        val bitrate = quality.bitrateKbps?.takeIf { it > 0 }
        if (lossless) {
            return AudioQualityProfile.of(
                tier = AudioQualityTier.Lossless,
                codec = quality.codec,
                container = quality.container,
                bitrateKbps = bitrate,
                sampleRateHz = quality.sampleRateHz,
                bitsPerSample = quality.bitDepth,
                channels = quality.channels,
                isLossless = true,
                evidence = evidenceOf(quality.verificationMethod),
            )
        }
        if (bitrate == null) return null
        return AudioQualityProfile.of(
            tier = AudioQualityTier.fromBitrateKbps(bitrate),
            codec = quality.codec,
            container = quality.container,
            bitrateKbps = bitrate,
            sampleRateHz = quality.sampleRateHz,
            bitsPerSample = quality.bitDepth,
            channels = quality.channels,
            isLossless = false,
            evidence = evidenceOf(quality.verificationMethod),
        )
    }
}
