package org.feeluown.mobile

import kotlinx.serialization.Serializable

/** 旧库键迁移状态；未识别与冲突项的旧键始终原样保留，绝不丢弃。 */
@Serializable
enum class LegacyMigrationStatus {
    MIGRATED,
    ALREADY_MIGRATED,
    UNRESOLVED,
    CONFLICT,
}

/**
 * 单条旧键迁移结果。
 *
 * [legacyKey] 永远是输入原键；已识别时 [recordingKey] 为 `lib-rec-*` 新录音键，[playbackResourceKey]
 * 为原播放资源键（含 provider/track/试听标记）。未识别或冲突时二者都回退保留 [legacyKey] 原值，
 * 且该键也会出现在 [LegacyLibraryMigrationResult.unresolvedKeys] 或 [conflictItems] 中。
 */
@Serializable
data class LegacyIdentityMapping(
    val legacyKey: String,
    val recordingKey: String,
    val playbackResourceKey: String,
    val confidence: Double,
    val isProvisional: Boolean,
    val status: LegacyMigrationStatus,
    val evidence: List<String> = emptyList(),
)

/** 冲突旧键的审计信息；[candidateRefs] 列出产生冲突的 `providerId:trackId` 候选。 */
@Serializable
data class LegacyMigrationConflict(
    val legacyKey: String,
    val reason: String,
    val candidateRefs: List<String> = emptyList(),
)

/** 旧身份迁移请求。收藏、歌单、历史三类旧库分别构造请求调用即可。 */
@Serializable
data class LegacyLibraryMigrationRequest(
    val legacyKeys: List<String>,
    val candidates: List<CatalogTrackCandidate>,
    /** 任意自定义旧键（如本地收藏条目 ID）到 `providerId:trackId` 候选引用的显式映射。 */
    val explicitBindings: Map<String, String> = emptyMap(),
    /** 上次迁移结果（可选）；仅用于在重跑已迁移键时保留原播放资源键。 */
    val previousMappings: List<LegacyIdentityMapping> = emptyList(),
)

@Serializable
data class LegacyLibraryMigrationResult(
    /** 与输入 legacyKeys 一一对应（保序且保留重复行，如歌单中重复收藏的同一曲目）。 */
    val mappings: List<LegacyIdentityMapping>,
    /** 未识别、已原样保留的旧键清单。 */
    val unresolvedKeys: List<String>,
    /** 冲突且已原样保留的旧键及冲突候选清单。 */
    val conflictItems: List<LegacyMigrationConflict>,
) {
    /** 全部原旧键（与输入一一对应），便于断言零丢失。 */
    val preservedOriginalKeys: List<String>
        get() = mappings.map { it.legacyKey }
}

/**
 * K6.22-A 旧收藏/旧歌单/旧历史身份迁移纯函数工具。
 *
 * 支持四类旧键：
 * - `providerId:trackId`：精确匹配来源引用；
 * - 纯 `trackId`：仅在候选列表中唯一确定来源（不跨多个 Provider 猜来源）时迁移，否则记冲突；
 * - `ct-...` V1 标题派生 ID：复用 [StableCatalogIdentityResolver] 的 legacyId 规则反查候选；
 * - 任意旧字符串：通过 [LegacyLibraryMigrationRequest.explicitBindings] 显式指定来源候选。
 *
 * 已带 `lib-rec-` 前缀的键视为已迁移，直接映射到自身，不生成二次派生 ID。
 */
object LegacyLibraryIdentityMigrator {
    fun migrate(request: LegacyLibraryMigrationRequest): LegacyLibraryMigrationResult {
        val entries = request.candidates.map { candidate ->
            CandidateEntry(
                candidate = candidate,
                ref = sourceRefOf(candidate),
                identity = LibraryTrackIdentityResolver.resolveCandidate(candidate),
                legacyV1Id = StableCatalogIdentityResolver.resolve(listOf(candidate)).legacyId,
            )
        }
        val mappings = ArrayList<LegacyIdentityMapping>(request.legacyKeys.size)
        val unresolvedKeys = ArrayList<String>()
        val conflicts = ArrayList<LegacyMigrationConflict>()

        request.legacyKeys.forEach { key ->
            val outcome = migrateOne(key, entries, request.explicitBindings, request.previousMappings)
            mappings += outcome.mapping
            when (outcome.mapping.status) {
                LegacyMigrationStatus.UNRESOLVED -> unresolvedKeys += key
                LegacyMigrationStatus.CONFLICT -> conflicts += LegacyMigrationConflict(
                    legacyKey = key,
                    reason = outcome.conflictReason ?: "conflict",
                    candidateRefs = outcome.candidateRefs,
                )
                LegacyMigrationStatus.MIGRATED,
                LegacyMigrationStatus.ALREADY_MIGRATED,
                -> Unit
            }
        }
        return LegacyLibraryMigrationResult(
            mappings = mappings,
            unresolvedKeys = unresolvedKeys,
            conflictItems = conflicts,
        )
    }

    /** 便捷重载：直接传入旧键列表与来源候选。 */
    fun migrateKeys(
        legacyKeys: List<String>,
        candidates: List<CatalogTrackCandidate>,
        explicitBindings: Map<String, String> = emptyMap(),
    ): LegacyLibraryMigrationResult = migrate(
        LegacyLibraryMigrationRequest(
            legacyKeys = legacyKeys,
            candidates = candidates,
            explicitBindings = explicitBindings,
        ),
    )

    /**
     * 从上次迁移结果重跑：使用原始 [LegacyIdentityMapping.legacyKey] 与已迁移键重放规则，
     * 保证已迁移项结果完全一致、不生成新 ID。
     */
    fun remigrate(
        previous: LegacyLibraryMigrationResult,
        candidates: List<CatalogTrackCandidate>,
        explicitBindings: Map<String, String> = emptyMap(),
    ): LegacyLibraryMigrationResult = migrate(
        LegacyLibraryMigrationRequest(
            legacyKeys = previous.mappings.map { it.legacyKey },
            candidates = candidates,
            explicitBindings = explicitBindings,
            previousMappings = previous.mappings,
        ),
    )

    private fun migrateOne(
        key: String,
        entries: List<CandidateEntry>,
        explicitBindings: Map<String, String>,
        previousMappings: List<LegacyIdentityMapping>,
    ): SingleOutcome {
        val explicitRef = explicitBindings[key]
        if (explicitRef != null) {
            val matches = entries.filter { it.ref == explicitRef }
            if (matches.isEmpty()) {
                return conflict(key, "explicit_binding_candidate_missing", listOf(explicitRef))
            }
            return mapMatchedGroup(key, matches, MatchMode.EXPLICIT, explicitRef)
        }

        if (key.startsWith(RECORDING_KEY_PREFIX)) {
            val previous = previousMappings.lastOrNull { it.legacyKey == key }
            val sameSourceMatches = entries.filter { it.identity.recordingKey == key }
            val uniqueRefs = sameSourceMatches.map { it.ref }.distinct()
            val playbackKey = when {
                previous != null -> previous.playbackResourceKey
                uniqueRefs.size == 1 -> representative(sameSourceMatches).identity.playbackResourceKey
                else -> key
            }
            return SingleOutcome(
                LegacyIdentityMapping(
                    legacyKey = key,
                    recordingKey = key,
                    playbackResourceKey = playbackKey,
                    confidence = previous?.confidence ?: 0.95,
                    isProvisional = previous?.isProvisional ?: false,
                    status = LegacyMigrationStatus.ALREADY_MIGRATED,
                    evidence = previous?.evidence ?: listOf("already_library_recording_key"),
                ),
            )
        }

        val exactRefMatches = entries.filter { it.ref == key }
        if (exactRefMatches.isNotEmpty()) {
            return mapMatchedGroup(key, exactRefMatches, MatchMode.EXACT_SOURCE_REF, key)
        }

        if (!key.contains(':')) {
            val bareTrackMatches = entries.filter { it.candidate.source.trackId == key }
            if (bareTrackMatches.isNotEmpty()) {
                val ambiguousKeys = bareTrackMatches.map { it.candidate.source.providerId to it.identity.recordingKey }.distinct()
                if (ambiguousKeys.size > 1) {
                    return conflict(
                        key,
                        "ambiguous_bare_track_id",
                        bareTrackMatches.map { it.ref }.distinct(),
                    )
                }
                return mapMatchedGroup(key, bareTrackMatches, MatchMode.BARE_TRACK_ID, key)
            }
        }

        if (key.startsWith(LEGACY_V1_PREFIX)) {
            val legacyMatches = entries.filter { it.legacyV1Id == key }
            if (legacyMatches.isNotEmpty()) {
                val recordingKeys = legacyMatches.map { it.identity.recordingKey }.distinct()
                if (recordingKeys.size > 1) {
                    return conflict(
                        key,
                        "legacy_ct_id_multiple_recordings",
                        legacyMatches.map { it.ref }.distinct(),
                    )
                }
                return mapMatchedGroup(key, legacyMatches, MatchMode.LEGACY_V1_ID, key)
            }
        }

        return SingleOutcome(
            LegacyIdentityMapping(
                legacyKey = key,
                recordingKey = key,
                playbackResourceKey = key,
                confidence = 0.0,
                isProvisional = true,
                status = LegacyMigrationStatus.UNRESOLVED,
                evidence = listOf("unrecognized_legacy_key_preserved"),
            ),
        )
    }

    private enum class MatchMode { EXPLICIT, EXACT_SOURCE_REF, BARE_TRACK_ID, LEGACY_V1_ID }

    private fun mapMatchedGroup(
        legacyKey: String,
        matches: List<CandidateEntry>,
        mode: MatchMode,
        matchToken: String,
    ): SingleOutcome {
        val recordingKeys = matches.map { it.identity.recordingKey }.distinct()
        if (recordingKeys.size > 1) {
            return conflict(
                legacyKey,
                "multiple_recordings_for_$matchToken",
                matches.map { it.ref }.distinct(),
            )
        }
        val rep = representative(matches)
        val baseIdentity = rep.identity
        val strongEvidence = baseIdentity.evidenceLevel in STRONG_EVIDENCE_LEVELS
        val confidence: Double
        val provisional: Boolean
        when (mode) {
            MatchMode.EXPLICIT,
            MatchMode.EXACT_SOURCE_REF,
            -> {
                confidence = when (baseIdentity.evidenceLevel) {
                    LibraryIdentityEvidenceLevel.ISRC -> 0.99
                    LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT -> 0.98
                    LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID -> 0.95
                    LibraryIdentityEvidenceLevel.NORMALIZED_METADATA -> 0.82
                    LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK -> 0.45
                }
                provisional = !strongEvidence
            }
            MatchMode.BARE_TRACK_ID -> {
                confidence = when (baseIdentity.evidenceLevel) {
                    LibraryIdentityEvidenceLevel.ISRC -> 0.94
                    LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT -> 0.92
                    LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID -> 0.88
                    LibraryIdentityEvidenceLevel.NORMALIZED_METADATA -> 0.74
                    LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK -> 0.38
                }
                provisional = true
            }
            MatchMode.LEGACY_V1_ID -> {
                confidence = if (strongEvidence) 0.85 else 0.68
                provisional = true
            }
        }
        val evidence = buildList {
            add("matched_by=${mode.name.lowercase()}")
            addAll(baseIdentity.evidence)
            if (matches.map { it.ref }.distinct().size > 1) {
                add("multiple_source_candidates=${matches.map { it.ref }.distinct().size}")
            }
        }
        return SingleOutcome(
            LegacyIdentityMapping(
                legacyKey = legacyKey,
                recordingKey = baseIdentity.recordingKey,
                playbackResourceKey = baseIdentity.playbackResourceKey,
                confidence = confidence.coerceIn(0.0, 1.0),
                isProvisional = provisional,
                status = LegacyMigrationStatus.MIGRATED,
                evidence = evidence,
            ),
        )
    }

    private fun representative(matches: List<CandidateEntry>): CandidateEntry =
        matches.sortedWith(
            compareBy<CandidateEntry>(
                { it.candidate.source.isPreview || !it.candidate.source.isFullTrack },
                { it.candidate.source.providerId },
                { it.candidate.source.trackId },
            ),
        ).first()

    private fun conflict(key: String, reason: String, refs: List<String>): SingleOutcome = SingleOutcome(
        mapping = LegacyIdentityMapping(
            legacyKey = key,
            recordingKey = key,
            playbackResourceKey = key,
            confidence = 0.0,
            isProvisional = true,
            status = LegacyMigrationStatus.CONFLICT,
            evidence = listOf(reason) + refs.map { "candidate=$it" },
        ),
        conflictReason = reason,
        candidateRefs = refs,
    )

    private fun sourceRefOf(candidate: CatalogTrackCandidate): String =
        "${candidate.source.providerId}:${candidate.source.trackId}"

    private class CandidateEntry(
        val candidate: CatalogTrackCandidate,
        val ref: String,
        val identity: LibraryTrackIdentity,
        val legacyV1Id: String,
    )

    private class SingleOutcome(
        val mapping: LegacyIdentityMapping,
        val conflictReason: String? = null,
        val candidateRefs: List<String> = emptyList(),
    )

    private const val RECORDING_KEY_PREFIX = "lib-rec-"
    private const val LEGACY_V1_PREFIX = "ct-"
    private val STRONG_EVIDENCE_LEVELS = setOf(
        LibraryIdentityEvidenceLevel.ISRC,
        LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT,
        LibraryIdentityEvidenceLevel.OFFICIAL_RELEASE_ID,
    )
}
