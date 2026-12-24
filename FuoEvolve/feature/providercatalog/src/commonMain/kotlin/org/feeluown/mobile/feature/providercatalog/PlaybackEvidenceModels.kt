package org.feeluown.mobile.feature.providercatalog

/** K6.22-H 10.4 固定中文测试集类别。 */
enum class ChineseSampleCategory {
    /** 中文流行 */
    CHINESE_POP,

    /** 经典华语 */
    CLASSIC_CHINESE,

    /** 中文摇滚 */
    CHINESE_ROCK,

    /** 民谣 */
    FOLK,

    /** 粤语歌曲 */
    CANTONESE,

    /** 国语翻唱 */
    MANDARIN_COVER,

    /** 纯音乐 */
    INSTRUMENTAL,

    /** 现场版本 */
    LIVE_VERSION,

    /** 不同发行版本 */
    RELEASE_EDITION,

    /** 其他 */
    OTHER,
}

/**
 * K6.22-H 10.5 八级播放与音质证据阶段。
 *
 * 各阶段含义严格分离，任何较低阶段或不同语义阶段的证据都不能替代或升级为本阶段证据。
 */
enum class PlaybackEvidenceStage {
    SEARCH_MATCHED,
    STREAM_URL_RESOLVED,
    STREAM_VERIFIED,
    DECODE_VERIFIED,
    PLAYER_PLAYBACK_VERIFIED,
    DEVICE_OUTPUT_VERIFIED,
    LOSSLESS_FORMAT_ONLY,
    LOSSLESS_VERIFIED,
}

/**
 * 单阶段证据记录。
 *
 * @property stage 证据对应阶段（只证明本阶段，不自动外推到其他阶段）
 * @property description 证据说明
 * @property verified 是否已核实
 * @property evidenceUrl 证据链接（可选，与 evidenceHash 至少一项非空）
 * @property evidenceHash 证据摘要哈希（可选）
 * @property timestamp 时间戳（ISO-8601 字符串）
 * @property playerContinuousPlayback PLAYER_PLAYBACK_VERIFIED 专用：真实播放器持续播放证据标志
 * @property deviceOutputConfirmed DEVICE_OUTPUT_VERIFIED 专用：真实设备输出证据标志（非播放器回调推断）
 * @property technicalEvidence LOSSLESS_VERIFIED 专用：可复核媒体技术证据（采样率/位深/频谱等），禁止仅填 Provider 标签
 */
data class StageEvidenceRecord(
    val stage: PlaybackEvidenceStage,
    val description: String,
    val verified: Boolean,
    val evidenceUrl: String? = null,
    val evidenceHash: String? = null,
    val timestamp: String = "",
    val playerContinuousPlayback: Boolean = false,
    val deviceOutputConfirmed: Boolean = false,
    val technicalEvidence: String = "",
) {
    val hasEvidenceReference: Boolean
        get() = !evidenceUrl.isNullOrBlank() || !evidenceHash.isNullOrBlank()
}

/** 逐曲证据链。 */
data class TrackEvidenceChain(
    val sampleId: String,
    val recordingKey: String,
    val licenseClass: CatalogAdmissionClass,
    val category: ChineseSampleCategory? = null,
    val records: List<StageEvidenceRecord> = emptyList(),
)

data class StageEvidenceCheckResult(
    val stage: PlaybackEvidenceStage,
    val valid: Boolean,
    val reasons: List<String>,
)

/**
 * 八级证据校验器（K6.22-H 10.5）。
 *
 * 强制规则：
 * - 只按目标 [PlaybackEvidenceStage] 自身的已核实记录判定，绝不从其它阶段外推升级；
 * - PLAYER_PLAYBACK_VERIFIED 必须具备 playerContinuousPlayback=true；
 * - DEVICE_OUTPUT_VERIFIED 必须具备本阶段已核实记录且 deviceOutputConfirmed=true，
 *   仅有播放器播放证据时声明 DEVICE_OUTPUT_VERIFIED 一律校验失败（拒绝升级）；
 * - LOSSLESS_VERIFIED 必须具备非空且非 Provider/格式标签的 technicalEvidence，
 *   LOSSLESS_FORMAT_ONLY 或 FLAC/SQ 等标签字符串不能升级为 LOSSLESS_VERIFIED。
 */
object PlaybackEvidenceValidator {
    private val pureFormatLabels = setOf(
        "flac",
        "ape",
        "wav",
        "alac",
        "pcm",
        "sq",
        "hq",
        "hi-res",
        "hires",
        "hi res",
        "lossless",
        "无损",
        "母带",
        "真无损",
    )

    fun hasSubstantiveTechnicalEvidence(technicalEvidence: String): Boolean {
        val text = technicalEvidence.trim()
        if (text.isEmpty()) return false
        val normalized = text.lowercase().removePrefix("format:").trim()
        if (normalized in pureFormatLabels) return false
        // 必须包含采样率/位深等数值证据，或频谱/编码参数等可复核技术描述，不能只是一句标签口号。
        val hasNumericSpec = text.any { it.isDigit() } &&
            (text.contains("hz", ignoreCase = true) ||
                text.contains("khz", ignoreCase = true) ||
                text.contains("bit", ignoreCase = true) ||
                text.contains("采样率") ||
                text.contains("位深"))
        val hasSpectrumEvidence = text.contains("频谱") || text.contains("spectrum", ignoreCase = true)
        return hasNumericSpec || hasSpectrumEvidence
    }

    fun validateStage(
        stage: PlaybackEvidenceStage,
        records: List<StageEvidenceRecord>,
    ): StageEvidenceCheckResult {
        val reasons = mutableListOf<String>()
        val candidates = records.filter { it.stage == stage }
        if (candidates.isEmpty()) {
            return StageEvidenceCheckResult(
                stage = stage,
                valid = false,
                reasons = listOf("缺少 ${stage.name} 阶段的证据记录，其他阶段证据不能外推替代"),
            )
        }

        val matching = candidates.filter { record ->
            val baseOk = record.verified &&
                record.description.isNotBlank() &&
                record.hasEvidenceReference &&
                stageSpecificSatisfied(stage, record, reasons = null)
            baseOk
        }

        if (matching.isEmpty()) {
            if (candidates.none { it.verified }) reasons.add("声明的阶段记录未核实（verified=false）")
            if (candidates.none { it.description.isNotBlank() && it.hasEvidenceReference }) {
                reasons.add("声明的阶段记录缺少证据说明或证据链接/摘要哈希")
            }
            when (stage) {
                PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED -> {
                    if (candidates.none { it.playerContinuousPlayback }) {
                        reasons.add("缺少真实播放器持续播放证据标志（playerContinuousPlayback）")
                    }
                }
                PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED -> {
                    if (candidates.none { it.deviceOutputConfirmed }) {
                        reasons.add("缺少真实设备输出证据标志（deviceOutputConfirmed），不得由播放器播放证据升级")
                    }
                }
                PlaybackEvidenceStage.LOSSLESS_VERIFIED -> {
                    if (candidates.none { hasSubstantiveTechnicalEvidence(it.technicalEvidence) }) {
                        reasons.add("缺少可复核媒体技术证据（采样率/位深/频谱），不能仅凭 Provider/FLAC 标签字符串")
                    }
                }
                else -> Unit
            }
            return StageEvidenceCheckResult(stage = stage, valid = false, reasons = reasons)
        }

        return StageEvidenceCheckResult(stage = stage, valid = true, reasons = emptyList())
    }

    fun validateClaim(
        chain: TrackEvidenceChain,
        claimedStage: PlaybackEvidenceStage,
    ): StageEvidenceCheckResult = validateStage(claimedStage, chain.records)

    /** 返回当前证据链中真正通过校验、可以对外声明的阶段集合（绝不包含被冒充的阶段）。 */
    fun verifiedStages(chain: TrackEvidenceChain): Set<PlaybackEvidenceStage> =
        PlaybackEvidenceStage.entries.filterTo(linkedSetOf()) { stage ->
            validateStage(stage, chain.records).valid
        }

    /** 便捷判定：能否声明已具备 [target] 阶段证据。 */
    fun canClaim(chain: TrackEvidenceChain, target: PlaybackEvidenceStage): Boolean =
        validateStage(target, chain.records).valid

    private fun stageSpecificSatisfied(
        stage: PlaybackEvidenceStage,
        record: StageEvidenceRecord,
        reasons: MutableList<String>?,
    ): Boolean = when (stage) {
        PlaybackEvidenceStage.PLAYER_PLAYBACK_VERIFIED -> {
            if (!record.playerContinuousPlayback) {
                reasons?.add("PLAYER_PLAYBACK_VERIFIED 缺少持续播放证据标志")
                false
            } else true
        }
        PlaybackEvidenceStage.DEVICE_OUTPUT_VERIFIED -> {
            if (!record.deviceOutputConfirmed) {
                reasons?.add("DEVICE_OUTPUT_VERIFIED 缺少真实设备输出证据标志")
                false
            } else true
        }
        PlaybackEvidenceStage.LOSSLESS_VERIFIED -> {
            if (!hasSubstantiveTechnicalEvidence(record.technicalEvidence)) {
                reasons?.add("LOSSLESS_VERIFIED 缺少可复核媒体技术证据")
                false
            } else true
        }
        else -> true
    }
}
