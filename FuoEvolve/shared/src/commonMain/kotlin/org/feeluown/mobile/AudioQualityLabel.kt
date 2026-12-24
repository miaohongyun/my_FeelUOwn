package org.feeluown.mobile

private const val AUDIO_QUALITY_LQ_MAX_BITRATE = 128_000L
private const val AUDIO_QUALITY_HQ_MIN_BITRATE = 256_000L
private const val UNVERIFIED_QUALITY_LABEL = "未验证"

private val LOSSLESS_AUDIO_MARKERS = listOf(
    "flac",
    "alac",
    "ape",
    "audio/wav",
    "audio/x-wav",
    "audio/raw",
    "aiff",
    "aifc",
    "audio/aif",
    "pcm",
    "lossless",
)

private val PROVIDER_AUDIO_QUALITY_LABELS = mapOf(
    "shq" to "SHQ",
    "hq" to "HQ",
    "hq<>" to "HQ",
    "sq" to "SQ",
    "sq<>" to "SQ",
    "lq" to "LQ",
    "lq<>" to "LQ",
    // YouTube / YouTube Music InnerTube audioQuality values. Prefer these
    // codec-aware provider tiers over comparing AAC/Opus bitrates to MP3.
    "audio_quality_high" to "HQ",
    "audio_quality_medium" to "SQ",
    "audio_quality_low" to "LQ",
    "audio_quality_ultralow" to "LQ",
)

/**
 * Converts provider-specific quality values into the small set of quality tiers
 * shown by the player. Codec/container names stay in [AudioFormatInfo] and must
 * not leak into the quality chip.
 *
 * Provider-declared tiers take precedence over generic bitrate thresholds. This
 * matters for efficient codecs such as AAC and Opus, where e.g. a medium-quality
 * stream may use a substantially lower bitrate than an MP3 stream of similar
 * perceptual quality.
 *
 * When a provider does not expose a quality tier, bitrate remains a conservative
 * fallback: 128 kbps and below is LQ, 129-255 kbps is SQ, 256 kbps and above is
 * HQ, while known lossless formats are SHQ.
 *
 * Hi-Res is deliberately not inferred here because bitrate/codec alone cannot
 * establish the required sample rate and bit depth.
 */
fun normalizedAudioQualityLabel(
    rawQuality: String?,
    formatInfo: AudioFormatInfo?,
    profile: AudioQualityProfile? = null,
): String? {
    // A structured profile wins over string sniffing: it was built by the provider or the
    // playback engine with an explicit tier and evidence, not inferred from a label.
    profile?.let { resolved ->
        if (resolved.tier == AudioQualityTier.Lossless || resolved.isLossless) {
            // K6.22-J：Provider 声明无损不等于已验证无损，必须有容器/频谱/播放器格式证据。
            return if (resolved.hasVerifiedLosslessEvidence) {
                AudioQualityTier.Lossless.shortLabel
            } else {
                UNVERIFIED_QUALITY_LABEL
            }
        }
        resolved.tier?.let { tier -> return tier.shortLabel }
    }

    val raw = rawQuality?.trim()?.takeIf(String::isNotEmpty)
    val normalizedRaw = raw?.lowercase()

    // 本地容器头未证实（或仅扩展名/来源声称）无损时，上游已标记为「未验证」；
    // 除非播放器输入格式回调确认无损，否则保持「未验证」，不得被当成普通字符串丢弃。
    if (normalizedRaw == UNVERIFIED_QUALITY_LABEL) {
        val confirmedByStreamFormat = formatInfo != null && isLosslessAudio(null, formatInfo)
        return if (confirmedByStreamFormat) AudioQualityTier.Lossless.shortLabel else UNVERIFIED_QUALITY_LABEL
    }

    if (isLosslessAudio(normalizedRaw, formatInfo)) {
        // K6.22-J：只有真实流格式参数（AudioFormatInfo 来自播放器输入格式回调）确认无损时才给 SHQ；
        // 仅凭 Provider 原始字符串或「候选/校验中」标签时不宣称 SHQ。
        val confirmedByStreamFormat = formatInfo != null && isLosslessAudio(null, formatInfo)
        if (confirmedByStreamFormat) return AudioQualityTier.Lossless.shortLabel
        return UNVERIFIED_QUALITY_LABEL
    }

    normalizedRaw?.let(PROVIDER_AUDIO_QUALITY_LABELS::get)?.let { return it }

    val bitrate = formatInfo?.averageBitrate?.takeIf { it > 0 }
        ?: normalizedRaw?.toLongOrNull()?.takeIf { it > 0 }
        ?: formatInfo?.peakBitrate?.takeIf { it > 0 }

    return audioQualityLabelForBitrate(bitrate)
}

fun audioQualityLabelForBitrate(bitrate: Long?): String? {
    if (bitrate == null || bitrate <= 0) return null
    return when {
        bitrate <= AUDIO_QUALITY_LQ_MAX_BITRATE -> "LQ"
        bitrate < AUDIO_QUALITY_HQ_MIN_BITRATE -> "SQ"
        else -> "HQ"
    }
}

private fun isLosslessAudio(rawQuality: String?, formatInfo: AudioFormatInfo?): Boolean {
    val description = buildList {
        rawQuality?.let(::add)
        formatInfo?.format?.lowercase()?.let(::add)
        formatInfo?.codec?.lowercase()?.let(::add)
    }.joinToString(" ")
    return LOSSLESS_AUDIO_MARKERS.any(description::contains)
}
