package org.feeluown.mobile

private val LOSSLESS_CODEC_MARKERS = setOf(
    "flac", "alac", "wav", "pcm", "ape", "wv", "wavpack", "aiff", "aif", "dsf", "dff",
)

private val LOSSY_CODEC_MARKERS = setOf(
    "mp3", "mpeg", "aac", "m4a", "ogg", "vorbis", "opus", "wma", "adts",
)

/** 码率/格式声明只能帮助分类，不能证明母带来源或未经过有损转码。 */
fun isLosslessAudioCodec(codec: String?, container: String? = null): Boolean {
    val values = listOfNotNull(codec, container)
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
    return values.any { value ->
        LOSSLESS_CODEC_MARKERS.any { marker -> value == marker || value.contains(marker) }
    }
}

fun isLossyAudioCodec(codec: String?, container: String? = null): Boolean {
    val values = listOfNotNull(codec, container)
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
    return values.any { value ->
        LOSSY_CODEC_MARKERS.any { marker -> value == marker || value.contains(marker) }
    }
}

/**
 * 计算统一音质档位。
 *
 * LOSSLESS_VERIFIED 必须同时具备：无损编码/容器、非声明式验证、明确的母带/授权分发来源，
 * 且没有已知有损转码链。仅有 FLAC 扩展名、容器头或标题 Hi-Res 只能得到
 * LOSSLESS_FORMAT_ONLY。这样避免把“格式像无损”误报成“母带已核实”。
 */
fun classifyQualityTier(evidence: QualityEvidence): QualityTier {
    val codec = evidence.codec
    val container = evidence.container
    val lossless = isLosslessAudioCodec(codec, container)
    val lossy = isLossyAudioCodec(codec, container)
    val verifiedMethod = evidence.verificationMethod in setOf(
        QualityVerificationMethod.CONTAINER_HEADER,
        QualityVerificationMethod.DECODER_REPORT,
        QualityVerificationMethod.SPECTRAL_ANALYSIS,
        QualityVerificationMethod.FINGERPRINT,
    )
    if (lossless) {
        val provenance = evidence.masterProvenance?.trim()?.lowercase().orEmpty()
        val hasKnownProvenance = provenance.isNotEmpty() &&
            provenance !in setOf("unknown", "unverified", "declared-only", "unknown-source")
        val hasLossyTranscode = evidence.transcodeHistory.any { step ->
            val normalized = step.trim().lowercase()
            isLossyAudioCodec(normalized) || normalized.contains("transcode") && !normalized.contains("lossless")
        }
        return if (verifiedMethod && hasKnownProvenance && !hasLossyTranscode) {
            QualityTier.LOSSLESS_VERIFIED
        } else {
            QualityTier.LOSSLESS_FORMAT_ONLY
        }
    }
    if (lossy || evidence.bitrateKbps != null) {
        val bitrate = evidence.bitrateKbps?.takeIf { it > 0 } ?: return QualityTier.UNKNOWN
        return when {
            bitrate >= 256 -> QualityTier.HIGH_BITRATE_LOSSY
            bitrate >= 64 -> QualityTier.STANDARD_AUDIO
            else -> QualityTier.UNKNOWN
        }
    }
    return QualityTier.UNKNOWN
}

/** 排序用档位，数字越大越优先；同档位再比较证据强度。 */
fun qualityTierRank(tier: QualityTier): Int = when (tier) {
    QualityTier.LOSSLESS_VERIFIED -> 5
    QualityTier.LOSSLESS_FORMAT_ONLY -> 4
    QualityTier.HIGH_BITRATE_LOSSY -> 3
    QualityTier.STANDARD_AUDIO -> 2
    QualityTier.UNKNOWN -> 1
}

fun qualityVerificationRank(method: QualityVerificationMethod): Int = when (method) {
    QualityVerificationMethod.FINGERPRINT -> 5
    QualityVerificationMethod.SPECTRAL_ANALYSIS -> 4
    QualityVerificationMethod.DECODER_REPORT -> 3
    QualityVerificationMethod.CONTAINER_HEADER -> 2
    QualityVerificationMethod.DECLARED -> 1
    QualityVerificationMethod.UNKNOWN -> 0
}

/** 仅用于排序，不改变展示档位；证据不足时宁可保守。 */
fun qualitySortScore(evidence: QualityEvidence): Int {
    val tier = qualityTierRank(classifyQualityTier(evidence)) * 100
    val verification = qualityVerificationRank(evidence.verificationMethod) * 5
    val bitrate = (evidence.bitrateKbps ?: 0).coerceIn(0, 2000) / 100
    return tier + verification + bitrate
}
