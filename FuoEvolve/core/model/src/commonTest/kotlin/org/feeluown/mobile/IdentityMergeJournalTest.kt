package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IdentityMergeJournalTest {
    private fun candidate(
        providerId: String,
        trackId: String,
        title: String = "晴天",
        artist: String = "周杰伦",
        album: String? = "叶惠美",
        durationMs: Long? = 269_000L,
        isrc: String? = null,
        fingerprint: String? = null,
    ): CatalogTrackCandidate = CatalogTrackCandidate(
        title = title,
        artists = listOf(ArtistRef(name = artist)),
        album = album,
        releaseDate = "2003-07-31",
        durationMs = durationMs,
        isrc = isrc,
        audioFingerprint = fingerprint,
        source = SourceTrackRef(providerId = providerId, trackId = trackId),
        capability = SourceCapabilityDeclaration(providerId = providerId),
    )

    private fun record(
        mergeId: String,
        sourceKey: String,
        targetKey: String,
        level: LibraryIdentityEvidenceLevel = LibraryIdentityEvidenceLevel.ISRC,
        confidence: Double = 0.99,
        evidence: List<String> = listOf("test_evidence"),
        createdAt: Long = 10_000L,
    ) = IdentityMergeRecord(
        mergeId = mergeId,
        sourceKey = sourceKey,
        targetKey = targetKey,
        evidenceLevel = level,
        confidence = confidence,
        evidence = evidence,
        createdAtEpochMillis = createdAt,
    )

    @Test
    fun strongIsrcFingerprintAndStrictMetadataEvidenceAutoMerge() {
        val journal = IdentityMergeJournal()

        val isrcDecision = journal.proposeMerge(
            mergeId = "m-isrc",
            sourceKey = "ct-old-zh",
            targetKey = "lib-rec-isrc-canonical",
            left = candidate("a", "1", title = "晴天", isrc = "TWA000300001"),
            right = candidate("b", "2", title = "Sunny Day", isrc = "twa000300001"),
            createdAtEpochMillis = 1_000L,
        )
        assertEquals(IdentityMergeDecisionStatus.APPLIED, isrcDecision.status)
        assertEquals("lib-rec-isrc-canonical", isrcDecision.canonicalKey)

        val fpDecision = journal.proposeMerge(
            mergeId = "m-fp",
            sourceKey = "ct-old-fp",
            targetKey = "lib-rec-fp-canonical",
            left = candidate("a", "3", title = "晴天", fingerprint = "fp-hash-1"),
            right = candidate("b", "4", title = "稻香", fingerprint = "fp-hash-1"),
            createdAtEpochMillis = 2_000L,
        )
        assertEquals(IdentityMergeDecisionStatus.APPLIED, fpDecision.status)
        assertEquals(
            LibraryIdentityEvidenceLevel.AUDIO_FINGERPRINT,
            journal.merges.first { it.mergeId == "m-fp" }.evidenceLevel,
        )

        val metaDecision = journal.proposeMerge(
            mergeId = "m-meta",
            sourceKey = "ct-old-meta",
            targetKey = "lib-rec-meta-canonical",
            left = candidate("a", "5", title = "晴天"),
            right = candidate("b", "6", title = "晴天 (正式版)"),
            createdAtEpochMillis = 3_000L,
        )
        assertEquals(IdentityMergeDecisionStatus.APPLIED, metaDecision.status)
        assertEquals(
            LibraryIdentityEvidenceLevel.NORMALIZED_METADATA,
            journal.merges.first { it.mergeId == "m-meta" }.evidenceLevel,
        )
        assertEquals("lib-rec-meta-canonical", journal.resolveCanonicalKey("ct-old-meta"))
    }

    @Test
    fun uncertainVersionConflictDifferentArtistAndIsrcConflictNeverAutoMerge() {
        val journal = IdentityMergeJournal()
        val base = candidate("a", "1", isrc = "TWA000300001")

        // 时长差异 >20s 导致 RecordingIdentityMatcher 返回 UNCERTAIN
        assertEquals(
            RecordingMatchStatus.UNCERTAIN,
            RecordingIdentityMatcher.compare(base, candidate("b", "2", durationMs = 340_000L)).status,
        )
        val uncertainDecision = journal.proposeMerge(
            "m-uncertain", "key-uncertain", "key-target", base, candidate("b", "2", durationMs = 340_000L), 1L,
        )
        assertEquals(IdentityMergeDecisionStatus.PENDING_REVIEW, uncertainDecision.status)
        assertEquals("key-uncertain", journal.resolveCanonicalKey("key-uncertain"))

        val studio = candidate("a", "3", title = "晴天")
        val live = candidate("b", "4", title = "晴天 (Live)")
        assertEquals(
            IdentityMergeDecisionStatus.PENDING_REVIEW,
            journal.proposeMerge("m-live", "key-studio", "key-live", studio, live, 2L).status,
        )
        assertEquals(
            IdentityMergeDecisionStatus.PENDING_REVIEW,
            journal.proposeMerge(
                "m-remix", "key-live-only", "key-remix", live, candidate("b", "5", title = "晴天 Remix"), 3L,
            ).status,
        )
        assertEquals(
            IdentityMergeDecisionStatus.PENDING_REVIEW,
            journal.proposeMerge(
                "m-artist", "key-artist", "key-target-artist",
                candidate("a", "6", title = "晴天", artist = "周杰伦"),
                candidate("b", "7", title = "晴天", artist = "别人"),
                4L,
            ).status,
        )
        assertEquals(
            IdentityMergeDecisionStatus.PENDING_REVIEW,
            journal.proposeMerge(
                "m-isrc-conflict", "key-isrc", "key-isrc-target",
                candidate("a", "8", isrc = "TWA000300001"),
                candidate("b", "9", isrc = "TWA000300002"),
                5L,
            ).status,
        )
        assertEquals(
            IdentityMergeDecisionStatus.PENDING_REVIEW,
            journal.apply(
                record(
                    "m-source-fallback", "src-a", "src-b",
                    level = LibraryIdentityEvidenceLevel.SOURCE_SCOPED_FALLBACK,
                    confidence = 1.0,
                ),
            ).status,
        )

        assertTrue(journal.activeMerges.isEmpty())
        assertEquals(6, journal.pending.size)
        listOf("key-uncertain", "key-studio", "key-live-only", "key-artist", "key-isrc", "src-a").forEach { key ->
            assertEquals(key, journal.resolveCanonicalKey(key))
        }

        // 重复提交相同待确认 mergeId 不重复堆积
        journal.proposeMerge("m-uncertain", "key-uncertain", "key-target", base, candidate("b", "2", durationMs = 340_000L), 1L)
        assertEquals(6, journal.pending.size)
    }

    @Test
    fun existingMappingIsNeverOverwrittenByNewMergeId() {
        val journal = IdentityMergeJournal()
        assertEquals(IdentityMergeDecisionStatus.APPLIED, journal.apply(record("m1", "oldA", "canonB")).status)
        val overwrite = journal.apply(record("m2", "oldA", "canonD"))
        assertEquals(IdentityMergeDecisionStatus.REJECTED, overwrite.status)
        assertEquals("active_source_already_mapped", overwrite.reason)
        assertEquals("canonB", journal.resolveCanonicalKey("oldA"))
        assertEquals("canonB", overwrite.canonicalKey)
        assertEquals(1, journal.activeMerges.size)
    }

    @Test
    fun rollbackRestoresOriginalKeyKeepsAuditAndReplayDoesNotResurrect() {
        val journal = IdentityMergeJournal()
        val m1 = record("m1", "A", "B", createdAt = 100L)
        val m2 = record("m2", "B", "C", createdAt = 200L)
        journal.apply(m1)
        journal.apply(m2)
        assertEquals("C", journal.resolveCanonicalKey("A"))

        // 同一 mergeId 重复 apply 幂等
        assertEquals(IdentityMergeDecisionStatus.IDEMPOTENT, journal.apply(m1).status)
        assertEquals(2, journal.merges.size)

        // 同 mergeId 不同负载拒绝
        assertEquals(
            IdentityMergeDecisionStatus.REJECTED,
            journal.apply(record("m1", "A", "D")).status,
        )

        assertTrue(journal.rollback("m1", rolledBackAtEpochMillis = 500L, reason = "误合并修正"))
        assertEquals("A", journal.resolveCanonicalKey("A"))
        assertEquals("C", journal.resolveCanonicalKey("B"))
        assertEquals(2, journal.merges.size)
        val rolled = journal.merges.first { it.mergeId == "m1" }
        assertTrue(rolled.rolledBack)
        assertEquals(500L, rolled.rolledBackAtEpochMillis)
        assertEquals("误合并修正", rolled.rollbackReason)
        assertTrue(journal.rollback("m1", rolledBackAtEpochMillis = 999L))
        assertEquals(500L, journal.merges.first { it.mergeId == "m1" }.rolledBackAtEpochMillis)
        assertFalse(journal.rollback("not-exist"))

        // 进程重放旧记录或重新提案都不能复活已回滚合并
        assertEquals(IdentityMergeDecisionStatus.IDEMPOTENT, journal.apply(m1).status)
        assertEquals("A", journal.resolveCanonicalKey("A"))
        assertTrue(journal.merges.first { it.mergeId == "m1" }.rolledBack)
    }

    @Test
    fun mergeChainCycleIsRejectedAndCorruptedSnapshotStillTerminates() {
        val journal = IdentityMergeJournal()
        journal.apply(record("m1", "A", "B"))
        journal.apply(record("m2", "B", "C"))
        assertEquals("C", journal.resolveCanonicalKey("A"))

        val cycleDecision = journal.apply(record("m3", "C", "A"))
        assertEquals(IdentityMergeDecisionStatus.REJECTED, cycleDecision.status)
        assertEquals("cycle_detected", cycleDecision.reason)
        assertEquals("C", journal.resolveCanonicalKey("A"))
        assertEquals(2, journal.activeMerges.size)

        assertEquals(IdentityMergeDecisionStatus.REJECTED, journal.apply(record("m-self", "X", "X")).status)

        // 模拟异常持久化快照里带环：解析也必须有限步终止
        val corrupted = IdentityMergeJournal.fromSnapshot(
            IdentityMergeJournalSnapshot(
                records = listOf(
                    record("r1", "x", "y"),
                    record("r2", "y", "z"),
                    record("r3", "z", "x"),
                ),
            ),
        )
        assertTrue(corrupted.resolveCanonicalKey("x") in setOf("x", "y", "z"))
        assertTrue(corrupted.resolveCanonicalKey("y") in setOf("x", "y", "z"))
    }

    @Test
    fun jsonAndSnapshotRecoverySimulateCrashAndReplayIdempotently() {
        val sourceCandidate = candidate("pa", "a-1", isrc = "TWA000300001")
        val targetCandidate = candidate("pb", "b-2", title = "Sunny Day", isrc = "TWA000300001")
        val sourceKey = "ct-legacy-100"
        val targetKey = LibraryTrackIdentityResolver.resolveCandidate(targetCandidate).recordingKey

        val journal = IdentityMergeJournal()
        journal.proposeMerge("m-crash-1", sourceKey, targetKey, sourceCandidate, targetCandidate, 1_000L)
        journal.proposeMerge("m-crash-2", "alias-2", sourceKey, sourceCandidate, targetCandidate, 2_000L)
        journal.proposeMerge(
            "m-crash-pending", "uncertain-key", targetKey,
            sourceCandidate, candidate("pc", "c-3", title = "晴天", durationMs = 340_000L), 3_000L,
        )
        journal.apply(record("m-crash-rolled", "temp-old", "temp-new", createdAt = 4_000L))
        journal.rollback("m-crash-rolled", rolledBackAtEpochMillis = 4_500L, reason = "manual undo")

        val persistedJson = journal.toJson()
        val restored = IdentityMergeJournal.fromJson(persistedJson)
        assertEquals(journal.toSnapshot(), restored.toSnapshot())
        assertEquals(journal.resolveCanonicalKey("alias-2"), restored.resolveCanonicalKey("alias-2"))
        assertEquals(targetKey, restored.resolveCanonicalKey("alias-2"))
        assertEquals("temp-old", restored.resolveCanonicalKey("temp-old"))
        assertEquals(1, restored.pending.size)

        // 中断恢复后重放所有旧 apply 均幂等，不重复产生边
        val beforeCount = restored.merges.size
        journal.merges.forEach { past ->
            val decision = restored.apply(past)
            assertTrue(
                decision.status == IdentityMergeDecisionStatus.IDEMPOTENT,
                "expected idempotent for ${past.mergeId}, got ${decision.status}",
            )
        }
        assertEquals(beforeCount, restored.merges.size)
        assertEquals(journal.activeMerges.size, restored.activeMerges.size)

        val snapshotRestored = IdentityMergeJournal.fromSnapshot(journal.toSnapshot())
        assertEquals(journal.toSnapshot(), snapshotRestored.toSnapshot())
        assertNotEquals("", restored.toJson())
        assertFalse(restored.activeMerges.any { it.mergeId == "m-crash-rolled" })
    }
}
