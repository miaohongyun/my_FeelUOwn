package org.feeluown.mobile

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** K6.22-A 合并申请裁决状态；只有 [APPLIED] 才代表写入了新的未回滚合并边。 */
@Serializable
enum class IdentityMergeDecisionStatus {
    APPLIED,
    IDEMPOTENT,
    PENDING_REVIEW,
    REJECTED,
}

/**
 * 可持久化的合并记录（合并台账审计条目）。
 *
 * [sourceKey] 为被合并的旧键/别名键，[targetKey] 为目标规范键。
 * 合并永不删除 [sourceKey]：[rolledBack] 为 true 时只是不再参与 [IdentityMergeJournal.resolveCanonicalKey]
 * 的别名指向，原记录仍保留在台账中供审计。
 */
@Serializable
data class IdentityMergeRecord(
    val mergeId: String,
    val sourceKey: String,
    val targetKey: String,
    val evidenceLevel: LibraryIdentityEvidenceLevel,
    val confidence: Double,
    val evidence: List<String> = emptyList(),
    val createdAtEpochMillis: Long,
    val rolledBack: Boolean = false,
    val rolledBackAtEpochMillis: Long? = null,
    val rollbackReason: String? = null,
)

/** 证据不足或存在冲突、未自动写入合并边的待确认候选关系。 */
@Serializable
data class PendingIdentityMerge(
    val mergeId: String,
    val sourceKey: String,
    val targetKey: String,
    val evidenceLevel: LibraryIdentityEvidenceLevel,
    val confidence: Double,
    val evidence: List<String>,
    val reason: String,
    val createdAtEpochMillis: Long,
)

/** [IdentityMergeJournal] 单次裁决结果；[canonicalKey] 返回裁决后 sourceKey 实际解析到的键。 */
@Serializable
data class IdentityMergeDecision(
    val status: IdentityMergeDecisionStatus,
    val mergeId: String,
    val canonicalKey: String,
    val reason: String? = null,
) {
    val edgeWritten: Boolean get() = status == IdentityMergeDecisionStatus.APPLIED
}

/** 合并台账的不可变序列化快照。 */
@Serializable
data class IdentityMergeJournalSnapshot(
    val records: List<IdentityMergeRecord> = emptyList(),
    val pendingCandidates: List<PendingIdentityMerge> = emptyList(),
)

/**
 * K6.22-A 可追踪、可回滚的身份合并台账（纯内存状态机 + 纯快照/JSON 持久化）。
 *
 * 规则约束：
 * - [proposeMerge] 使用 [RecordingIdentityMatcher] 与版本标记严格判定：UNCERTAIN、版本冲突、
 *   ISRC/指纹冲突、同名不同歌手或严格元数据不一致时，绝不写入合并边，只记录 [PendingIdentityMerge]；
 * - 只有相同 ISRC、相同音频指纹、或严格元数据匹配（无版本冲突且非不确定状态）才自动写边；
 * - [apply] 对直接写入的记录做证据等级与置信度门禁；SOURCE_SCOPED_FALLBACK 永远不允许自动合并；
 * - 旧键永不删除，每个 sourceKey 最多只有一条生效出边（禁止静默覆盖）；[rollback] 后原映射恢复；
 * - [resolveCanonicalKey] 带访问集合检测，任何合并链（含从异常快照恢复的环路）都不会死循环；
 * - 相同 mergeId 重复提交幂等，已回滚的 mergeId 重放不会复活合并边。
 */
class IdentityMergeJournal private constructor(
    private val records: MutableList<IdentityMergeRecord>,
    private val pendingCandidates: MutableList<PendingIdentityMerge>,
) {
    constructor() : this(mutableListOf(), mutableListOf())

    /** 全部历史记录（含已回滚条目），按写入顺序排列。 */
    val merges: List<IdentityMergeRecord>
        get() = records.toList()

    /** 当前生效（未回滚）的合并边。 */
    val activeMerges: List<IdentityMergeRecord>
        get() = records.filterNot { it.rolledBack }

    /** 尚未自动合并、等待人工或更强证据确认的候选关系。 */
    val pending: List<PendingIdentityMerge>
        get() = pendingCandidates.toList()

    /**
     * 评估一对来源候选是否允许自动合并，并写入合并边或待确认列表。
     */
    fun proposeMerge(
        mergeId: String,
        sourceKey: String,
        targetKey: String,
        left: CatalogTrackCandidate,
        right: CatalogTrackCandidate,
        createdAtEpochMillis: Long,
    ): IdentityMergeDecision {
        if (mergeId.isBlank() || sourceKey.isBlank() || targetKey.isBlank()) {
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.REJECTED,
                mergeId,
                resolveCanonicalKey(sourceKey),
                "blank_merge_id_or_key",
            )
        }
        findRecord(mergeId)?.let { existing ->
            val samePair = existing.sourceKey == sourceKey && existing.targetKey == targetKey
            return IdentityMergeDecision(
                if (samePair) IdentityMergeDecisionStatus.IDEMPOTENT else IdentityMergeDecisionStatus.REJECTED,
                mergeId,
                resolveCanonicalKey(sourceKey),
                if (samePair) "merge_id_already_recorded" else "merge_id_payload_conflict",
            )
        }
        pendingCandidates.firstOrNull { it.mergeId == mergeId }?.let { existingPending ->
            val samePair = existingPending.sourceKey == sourceKey && existingPending.targetKey == targetKey
            return IdentityMergeDecision(
                if (samePair) IdentityMergeDecisionStatus.IDEMPOTENT else IdentityMergeDecisionStatus.REJECTED,
                mergeId,
                resolveCanonicalKey(sourceKey),
                if (samePair) "duplicate_pending_proposal" else "merge_id_payload_conflict",
            )
        }

        val leftForMatch = left.copy(title = LibraryTrackIdentityResolver.stripPromotionalSuffixes(left.title))
        val rightForMatch = right.copy(title = LibraryTrackIdentityResolver.stripPromotionalSuffixes(right.title))
        val match = RecordingIdentityMatcher.compare(leftForMatch, rightForMatch)
        val leftVersions = versionKindsOf(left)
        val rightVersions = versionKindsOf(right)
        val leftIsrc = LibraryTrackIdentityResolver.normalizeIsrc(left.isrc)
        val rightIsrc = LibraryTrackIdentityResolver.normalizeIsrc(right.isrc)
        val leftFp = left.audioFingerprint?.trim()?.takeIf(String::isNotEmpty)
        val rightFp = right.audioFingerprint?.trim()?.takeIf(String::isNotEmpty)
        val leftTitle = LibraryTrackIdentityResolver.normalizeTitleWithoutPromo(left.title)
        val rightTitle = LibraryTrackIdentityResolver.normalizeTitleWithoutPromo(right.title)
        val leftArtists = LibraryTrackIdentityResolver.artistSetKey(
            left.artists.joinToString(",") { it.name },
        )
        val rightArtists = LibraryTrackIdentityResolver.artistSetKey(
            right.artists.joinToString(",") { it.name },
        )

        val level: LibraryIdentityEvidenceLevel
        val confidence: Double
        val reason: String?
        val extraEvidence: List<String>
        when {
            SongVersionMatcher.conflicts(leftVersions, rightVersions) -> {
                level = LibraryIdentityEvidenceLevel.NORMALIZED_METADATA
                confidence = match.confidence.coerceAtMost(0.5)
                reason = "version_conflict:$leftVersions vs $rightVersions"
                extraEvidence = match.evidence
            }
            leftIsrc != null && rightIsrc != null && leftIsrc != rightIsrc -> {
                level = LibraryIdentityEvidenceLevel.NORMALIZED_METADATA
                confidence = match.confidence.coerceAtMost(0.3)
                reason = "isrc_conflict"
                extraEvidence = match.evidence
            }
            leftIsrc != null && leftIsrc == rightIsrc -> {
                level = LibraryIdentityEvidenceLevel.ISRC
                confidence = 0.99
                reason = null
                extraEvidence = match.evidence + "isrc_equal:$leftIsrc"
            }
            leftFp != null && rightFp != null && leftFp != rightFp -> {
                level = LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT
                confidence = match.confidence.coerceAtMost(0.3)
                reason = "audio_fingerprint_conflict"
                extraEvidence = match.evidence
            }
            leftFp != null && leftFp == rightFp -> {
                level = LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT
                confidence = 0.99
                reason = null
                extraEvidence = match.evidence + "audio_fingerprint_equal"
            }
            match.status == RecordingMatchStatus.SAME_RECORDING &&
                leftTitle.isNotBlank() && leftTitle == rightTitle &&
                leftArtists.isNotBlank() && leftArtists == rightArtists -> {
                level = LibraryIdentityEvidenceLevel.NORMALIZED_METADATA
                confidence = match.confidence
                reason = null
                extraEvidence = match.evidence + "strict_metadata_equal"
            }
            else -> {
                level = LibraryIdentityEvidenceLevel.NORMALIZED_METADATA
                confidence = match.confidence
                reason = when (match.status) {
                    RecordingMatchStatus.UNCERTAIN -> "uncertain_match"
                    RecordingMatchStatus.DIFFERENT_RECORDING -> "different_recording"
                    else -> "strict_metadata_not_satisfied:${match.status.name}"
                }
                extraEvidence = match.evidence
            }
        }

        if (reason != null) {
            pendingCandidates += PendingIdentityMerge(
                mergeId = mergeId,
                sourceKey = sourceKey,
                targetKey = targetKey,
                evidenceLevel = level,
                confidence = confidence.coerceIn(0.0, 1.0),
                evidence = extraEvidence,
                reason = reason,
                createdAtEpochMillis = createdAtEpochMillis,
            )
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.PENDING_REVIEW,
                mergeId,
                resolveCanonicalKey(sourceKey),
                reason,
            )
        }

        return apply(
            IdentityMergeRecord(
                mergeId = mergeId,
                sourceKey = sourceKey,
                targetKey = targetKey,
                evidenceLevel = level,
                confidence = confidence.coerceIn(0.0, 1.0),
                evidence = extraEvidence,
                createdAtEpochMillis = createdAtEpochMillis,
            ),
        )
    }

    /**
     * 直接写入一条已组装的合并记录（或从持久化队列重放）。
     * 会做幂等、证据门禁、已有出边防覆盖与环路检查。
     */
    fun apply(record: IdentityMergeRecord): IdentityMergeDecision {
        if (record.mergeId.isBlank() || record.sourceKey.isBlank() || record.targetKey.isBlank()) {
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.REJECTED,
                record.mergeId,
                resolveCanonicalKey(record.sourceKey),
                "blank_merge_id_or_key",
            )
        }
        if (record.sourceKey == record.targetKey) {
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.REJECTED,
                record.mergeId,
                record.sourceKey,
                "self_merge_not_allowed",
            )
        }
        findRecord(record.mergeId)?.let { existing ->
            val samePayload = existing.sourceKey == record.sourceKey && existing.targetKey == record.targetKey
            return IdentityMergeDecision(
                if (samePayload) IdentityMergeDecisionStatus.IDEMPOTENT else IdentityMergeDecisionStatus.REJECTED,
                record.mergeId,
                resolveCanonicalKey(record.sourceKey),
                when {
                    !samePayload -> "merge_id_payload_conflict"
                    existing.rolledBack -> "already_rolled_back"
                    else -> "merge_id_already_applied"
                },
            )
        }

        if (!isStrongEnoughForAutoMerge(record)) {
            pendingCandidates += PendingIdentityMerge(
                mergeId = record.mergeId,
                sourceKey = record.sourceKey,
                targetKey = record.targetKey,
                evidenceLevel = record.evidenceLevel,
                confidence = record.confidence,
                evidence = record.evidence,
                reason = "insufficient_evidence_for_auto_merge",
                createdAtEpochMillis = record.createdAtEpochMillis,
            )
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.PENDING_REVIEW,
                record.mergeId,
                resolveCanonicalKey(record.sourceKey),
                "insufficient_evidence_for_auto_merge",
            )
        }

        if (activeEdges().containsKey(record.sourceKey)) {
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.REJECTED,
                record.mergeId,
                resolveCanonicalKey(record.sourceKey),
                "active_source_already_mapped",
            )
        }

        if (wouldCreateCycle(record.sourceKey, record.targetKey)) {
            return IdentityMergeDecision(
                IdentityMergeDecisionStatus.REJECTED,
                record.mergeId,
                resolveCanonicalKey(record.sourceKey),
                "cycle_detected",
            )
        }

        records += record.copy(
            confidence = record.confidence.coerceIn(0.0, 1.0),
            rolledBack = false,
        )
        return IdentityMergeDecision(
            IdentityMergeDecisionStatus.APPLIED,
            record.mergeId,
            resolveCanonicalKey(record.sourceKey),
        )
    }

    /**
     * 回滚指定合并边：标记 [IdentityMergeRecord.rolledBack] 并保留审计记录，不删除旧键。
     * 重复回滚幂等；mergeId 不存在时返回 false。
     */
    fun rollback(
        mergeId: String,
        rolledBackAtEpochMillis: Long? = null,
        reason: String? = null,
    ): Boolean {
        val index = records.indexOfFirst { it.mergeId == mergeId }
        if (index < 0) return false
        val current = records[index]
        if (!current.rolledBack) {
            records[index] = current.copy(
                rolledBack = true,
                rolledBackAtEpochMillis = rolledBackAtEpochMillis,
                rollbackReason = reason,
            )
        }
        return true
    }

    /**
     * 沿未回滚合并边解析最终规范键；旧键本身不被修改或删除。
     * 若外部直接注入的快照含环路，依靠访问集合保证有限步内终止。
     */
    fun resolveCanonicalKey(key: String): String {
        val edges = activeEdges()
        var current = key
        val visited = mutableSetOf<String>()
        while (visited.add(current)) {
            current = edges[current] ?: return current
        }
        return current
    }

    /** 批量解析旧键列表，保持输入顺序与重复项（如歌单重复曲目）。 */
    fun resolveCanonicalKeys(keys: Iterable<String>): List<String> = keys.map(::resolveCanonicalKey)

    /** 生成不可变快照用于持久化。 */
    fun toSnapshot(): IdentityMergeJournalSnapshot = IdentityMergeJournalSnapshot(
        records = records.toList(),
        pendingCandidates = pendingCandidates.toList(),
    )

    /** 序列化为 JSON（包含已回滚历史与待确认候选），供持久化到文件。 */
    fun toJson(): String = JSON_FORMAT.encodeToString(toSnapshot())

    private fun findRecord(mergeId: String): IdentityMergeRecord? =
        records.firstOrNull { it.mergeId == mergeId }

    private fun activeEdges(): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        records.forEach { record ->
            if (!record.rolledBack && !result.containsKey(record.sourceKey)) {
                result[record.sourceKey] = record.targetKey
            }
        }
        return result
    }

    private fun wouldCreateCycle(sourceKey: String, targetKey: String): Boolean {
        val edges = activeEdges().toMutableMap()
        edges[sourceKey] = targetKey
        var current = targetKey
        val visited = mutableSetOf<String>()
        while (visited.add(current)) {
            if (current == sourceKey) return true
            current = edges[current] ?: return false
        }
        // 指向了已有的异常环路同样拒绝新增边。
        return true
    }

    private fun isStrongEnoughForAutoMerge(record: IdentityMergeRecord): Boolean {
        if (record.evidence.any { entry ->
                entry.contains("version_conflict") || entry.contains("isrc_conflict") ||
                    entry.startsWith("uncertain_match")
            }
        ) {
            return false
        }
        return when (record.evidenceLevel) {
            LibraryIdentityEvidenceLevel.ISRC,
            LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT,
            -> record.confidence >= 0.90
            LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID -> record.confidence >= 0.95
            LibraryIdentityEvidenceLevel.NORMALIZED_METADATA -> record.confidence >= 0.88
            LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK -> false
        }
    }

    private fun versionKindsOf(candidate: CatalogTrackCandidate): Set<SongVersionKind> =
        candidate.version.kinds + SongVersionMatcher.kindsOf(candidate.title, candidate.album)

    companion object {
        private val JSON_FORMAT = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        /** 从持久化快照恢复台账；保留全部历史与回滚标记。 */
        fun fromSnapshot(snapshot: IdentityMergeJournalSnapshot): IdentityMergeJournal =
            IdentityMergeJournal(
                records = snapshot.records.toMutableList(),
                pendingCandidates = snapshot.pendingCandidates.toMutableList(),
            )

        /** 从 JSON 文件内容恢复台账，用于模拟进程中断后的重放恢复。 */
        fun fromJson(json: String): IdentityMergeJournal =
            fromSnapshot(JSON_FORMAT.decodeFromString<IdentityMergeJournalSnapshot>(json))
    }
}
