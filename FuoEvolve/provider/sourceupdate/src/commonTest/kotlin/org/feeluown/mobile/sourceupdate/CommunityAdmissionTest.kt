package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.2.1 准入状态机测试。
 *
 * 这里守的是「不许跳级」：一条证据只够走一步，想直接跳到 DEFAULT_ELIGIBLE 必须失败。
 */
class CommunityAdmissionTest {

    private fun record(
        status: AdmissionStatus,
        evidence: Set<AdmissionEvidence> = emptySet(),
    ) = AdmissionRecord("synthetic", status, evidence, "test")

    private fun allEvidence(): Set<AdmissionEvidence> = AdmissionEvidence.entries.toSet()

    @Test
    fun thirteenRecordsMatchTheFocusCatalog() {
        assertEquals(13, CommunityAdmissionLedger.records.size, "准入台账必须覆盖 13 条")
        assertTrue(CommunityAdmissionLedger.missingIds().isEmpty(), "不得有缺登记的候选")
        assertEquals(
            CommunityAuditCatalog.FOCUS_CANDIDATE_IDS,
            CommunityAdmissionLedger.records.map { it.candidateId },
            "顺序必须与重点审计目录一致",
        )
    }

    @Test
    fun noCandidateIsDefaultEligible() {
        assertTrue(
            CommunityAdmissionLedger.defaultEligibleIds().isEmpty(),
            "本阶段不得有任何候选达到 DEFAULT_ELIGIBLE：${CommunityAdmissionLedger.defaultEligibleIds()}",
        )
        assertFalse(
            CommunityAdmissionLedger.records.any { it.status.isRuntimeStage },
            "不得有候选进入运行时验证区间",
        )
    }

    @Test
    fun nothingGoesBeyondStaticBlock() {
        assertTrue(
            CommunityAdmissionLedger.beyondStaticBlockIds().isEmpty(),
            "13 条全部停在静态阶段：${CommunityAdmissionLedger.beyondStaticBlockIds()}",
        )
        assertEquals(
            13,
            CommunityAdmissionLedger.countByStatus().values.sum(),
            "状态计数必须覆盖全部 13 条",
        )
    }

    @Test
    fun blockedCannotJumpToRuntimeCompatible() {
        val blocked = record(AdmissionStatus.STATIC_BLOCKED, allEvidence())
        val result = AdmissionPolicy.transition(blocked, AdmissionStatus.RUNTIME_COMPATIBLE)
        assertTrue(result is AdmissionTransition.Rejected, "BLOCKED 不得进入运行时")
        assertTrue(result.reason.contains("禁止状态跳跃"), "必须报状态跳跃：${result.reason}")
        assertFalse(AdmissionPolicy.transitionAllowed(AdmissionStatus.STATIC_BLOCKED, AdmissionStatus.RUNTIME_COMPATIBLE))
    }

    @Test
    fun cleanQuarantinedCannotJumpToDefaultEligible() {
        val clean = record(AdmissionStatus.STATIC_CLEAN_QUARANTINED, allEvidence())
        val result = AdmissionPolicy.transition(clean, AdmissionStatus.DEFAULT_ELIGIBLE)
        assertTrue(result is AdmissionTransition.Rejected, "静态 CLEAN 不得直达默认启用")
        assertTrue(result.reason.contains("禁止状态跳跃"))
    }

    @Test
    fun skippingARealWorldStepIsRejected() {
        // 静态隔离 → 真实搜索，中间必须经过 RUNTIME_COMPATIBLE。
        val clean = record(AdmissionStatus.STATIC_CLEAN_QUARANTINED, allEvidence())
        assertFalse(AdmissionPolicy.transitionAllowed(AdmissionStatus.STATIC_CLEAN_QUARANTINED, AdmissionStatus.REAL_SEARCH_PASSED))
        assertTrue(AdmissionPolicy.transitionAllowed(AdmissionStatus.STATIC_CLEAN_QUARANTINED, AdmissionStatus.RUNTIME_COMPATIBLE))
        assertTrue(AdmissionPolicy.transitionAllowed(AdmissionStatus.RUNTIME_COMPATIBLE, AdmissionStatus.REAL_SEARCH_PASSED))
    }

    @Test
    fun fullEvidenceWalksTheWholeChain() {
        var current = record(AdmissionStatus.STATIC_CLEAN_QUARANTINED, allEvidence())
        val chain = listOf(
            AdmissionStatus.RUNTIME_COMPATIBLE,
            AdmissionStatus.REAL_SEARCH_PASSED,
            AdmissionStatus.REAL_RESOLVE_PASSED,
            AdmissionStatus.REAL_AUDIO_RESPONSE_PASSED,
            AdmissionStatus.REAL_PLAYBACK_PASSED,
            AdmissionStatus.DEFAULT_ELIGIBLE,
        )
        chain.forEach { target ->
            val result = AdmissionPolicy.transition(current, target)
            assertTrue(result is AdmissionTransition.Allowed, "$target 应被允许：$result")
            current = current.copy(status = target)
        }
        assertEquals(AdmissionStatus.DEFAULT_ELIGIBLE, current.status)
    }

    @Test
    fun missingLicenseBlocksRuntimeEntry() {
        val evidence = allEvidence() - AdmissionEvidence.LICENSE_EVIDENCE
        val result = AdmissionPolicy.transition(
            record(AdmissionStatus.STATIC_CLEAN_QUARANTINED, evidence),
            AdmissionStatus.RUNTIME_COMPATIBLE,
        )
        assertTrue(result is AdmissionTransition.Rejected)
        assertTrue(result.reason.contains("LICENSE_EVIDENCE"), "必须点名缺哪条证据：${result.reason}")
    }

    @Test
    fun missingDomainReviewBlocksRuntimeEntry() {
        val evidence = allEvidence() - AdmissionEvidence.INDEPENDENT_DOMAIN_REVIEW
        val result = AdmissionPolicy.transition(
            record(AdmissionStatus.STATIC_CLEAN_QUARANTINED, evidence),
            AdmissionStatus.RUNTIME_COMPATIBLE,
        )
        assertTrue(result is AdmissionTransition.Rejected)
        assertTrue(result.reason.contains("INDEPENDENT_DOMAIN_REVIEW"))
    }

    @Test
    fun missingPlaybackEvidenceBlocksDefaultEligible() {
        val evidence = allEvidence() - AdmissionEvidence.REAL_PLAYBACK_OK
        val result = AdmissionPolicy.transition(
            record(AdmissionStatus.REAL_PLAYBACK_PASSED, evidence),
            AdmissionStatus.DEFAULT_ELIGIBLE,
        )
        assertTrue(result is AdmissionTransition.Rejected, "没有真实播放证据不得默认启用")
        assertTrue(result.reason.contains("REAL_PLAYBACK_OK"))
    }

    @Test
    fun shaMatchAloneNeverCountsAsLicense() {
        // SHA 一致 ≠ 授权。这条不变量必须能从台账本身查出来。
        CommunityAdmissionLedger.records.forEach { rec ->
            if (AdmissionEvidence.LEDGER_SHA_MATCH in rec.evidence) {
                assertFalse(
                    AdmissionEvidence.LICENSE_EVIDENCE in rec.evidence,
                    "${rec.candidateId} 把 SHA 一致当成了授权证据",
                )
            }
        }
        assertTrue(
            CommunityAdmissionLedger.records.none { AdmissionEvidence.LICENSE_EVIDENCE in it.evidence },
            "本阶段没有任何候选拿到授权证据",
        )
    }

    @Test
    fun blockedRecordsNeverClaimNoBlockRule() {
        CommunityAdmissionLedger.records
            .filter { it.status == AdmissionStatus.STATIC_BLOCKED }
            .forEach { rec ->
                assertFalse(
                    AdmissionEvidence.NO_BLOCK_RULE in rec.evidence,
                    "${rec.candidateId} 是 STATIC_BLOCKED 却声称无 BLOCK 命中",
                )
            }
    }

    @Test
    fun rejectedIsTerminal() {
        assertTrue(AdmissionPolicy.allowedNext(AdmissionStatus.REJECTED).isEmpty(), "REJECTED 不得再转出")
        val result = AdmissionPolicy.transition(
            record(AdmissionStatus.REJECTED, allEvidence()),
            AdmissionStatus.STATIC_CLEAN_QUARANTINED,
        )
        assertTrue(result is AdmissionTransition.Rejected)
    }

    @Test
    fun staticBlockedOnlyEscapesToRejected() {
        assertEquals(
            setOf(AdmissionStatus.REJECTED),
            AdmissionPolicy.allowedNext(AdmissionStatus.STATIC_BLOCKED),
            "重新下载/重新扫描不构成解除阻断的理由",
        )
    }

    @Test
    fun needsReviewAndBlockedHaveDifferentTransitions() {
        // K6.2.2：待审查可以继续往下走（补证据后重新审查），阻断不行。
        assertEquals(
            setOf(
                AdmissionStatus.STATIC_BLOCKED,
                AdmissionStatus.STATIC_CLEAN_QUARANTINED,
                AdmissionStatus.REJECTED,
            ),
            AdmissionPolicy.allowedNext(AdmissionStatus.STATIC_NEEDS_REVIEW),
            "待审查必须能走到「审查通过」或「审查不通过」，而不是只能拒绝",
        )
        assertTrue(
            AdmissionPolicy.transitionAllowed(
                AdmissionStatus.STATIC_NEEDS_REVIEW,
                AdmissionStatus.STATIC_BLOCKED,
            ),
            "待审查发现实质问题后可以转为阻断",
        )
        assertFalse(
            AdmissionPolicy.transitionAllowed(AdmissionStatus.STATIC_BLOCKED, AdmissionStatus.STATIC_CLEAN_QUARANTINED),
            "阻断不能直接变成审查通过",
        )
        assertFalse(
            AdmissionPolicy.transitionAllowed(AdmissionStatus.STATIC_NEEDS_REVIEW, AdmissionStatus.DEFAULT_ELIGIBLE),
            "待审查也不能跳过运行时直接默认启用",
        )
    }

    @Test
    fun staticStageNeedsNoEvidenceButRuntimeDoes() {
        val noEvidence = record(AdmissionStatus.STATIC_NEEDS_REVIEW, emptySet())
        // 静态阶段内部流转（待审查 → 隔离区）不设证据门槛：那是重新审查的结果，不是升级。
        val toQuarantine = AdmissionPolicy.transition(noEvidence, AdmissionStatus.STATIC_CLEAN_QUARANTINED)
        assertTrue(toQuarantine is AdmissionTransition.Allowed, "静态阶段内部流转不设证据门槛：$toQuarantine")

        // 但进入运行时必须带齐证据。
        val toRuntime = AdmissionPolicy.transition(noEvidence, AdmissionStatus.RUNTIME_COMPATIBLE)
        assertTrue(toRuntime is AdmissionTransition.Rejected, "缺证据不得进入运行时")
    }

    @Test
    fun processGapCandidatesStayPendingNotBlocked() {
        // K6.3：V6 已完成全量扫描并发现实质风险，不再属于纯流程缺口；忆音仍是域名未审。
        listOf("yiyin").forEach { id ->
            assertEquals(
                AdmissionStatus.STATIC_NEEDS_REVIEW,
                CommunityAdmissionLedger.statusOf(id),
                "$id 只是没审完，不是已发现风险",
            )
            assertFalse(CommunityAdmissionLedger.statusOf(id).isStaticBlock, "$id 不应被标成阻断")
        }
        assertTrue(
            CommunityAdmissionLedger.defaultEligibleIds().isEmpty(),
            "待审查同样不能默认启用",
        )
    }

    @Test
    fun blockedCandidatesRemainBlocked() {
        listOf(
            "changqing", "stellarwave", "molan", "qdy", "yuningxi", "suyin", "fish-music",
            "music-downloader-v6",
        ).forEach { id ->
            assertEquals(
                AdmissionStatus.STATIC_BLOCKED,
                CommunityAdmissionLedger.statusOf(id),
                "$id 的实质风险结论必须保留",
            )
        }
    }

    @Test
    fun v6CompleteScanUpgradesEvidenceNotDefaultEligibility() {
        val record = CommunityAdmissionLedger.recordOf("music-downloader-v6")!!
        assertEquals(AdmissionStatus.STATIC_BLOCKED, record.status)
        assertTrue(record.reason.contains("完整扫描覆盖 100%"), "状态变更必须写明新证据：${record.reason}")
        assertTrue(record.reason.contains("59,199"))
        assertTrue(record.reason.contains("会员绕过"))
        assertTrue(AdmissionEvidence.LEDGER_SHA_MATCH in record.evidence)
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
    }

    @Test
    fun k64MolanBytesUpgradeEvidenceNotEligibility() {
        val record = CommunityAdmissionLedger.recordOf("molan")!!
        assertEquals(AdmissionStatus.STATIC_BLOCKED, record.status)
        assertTrue(record.reason.contains("39,490"), "状态变更必须写明 K6.4 全量扫描证据：${record.reason}")
        assertTrue(AdmissionEvidence.LEDGER_SHA_MATCH in record.evidence)
        assertFalse(AdmissionEvidence.LICENSE_EVIDENCE in record.evidence)
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
    }

    @Test
    fun k64StellarwaveLicenseConflictDoesNotBecomeApproval() {
        val record = CommunityAdmissionLedger.recordOf("stellarwave")!!
        assertEquals(AdmissionStatus.STATIC_BLOCKED, record.status)
        assertTrue(record.reason.contains("GPL v3") && record.reason.contains("MIT"), "许可证冲突必须入账")
        assertFalse(AdmissionEvidence.LICENSE_EVIDENCE in record.evidence)
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
    }

    @Test
    fun requiredEvidenceGrowsAlongTheChain() {
        val chain = listOf(
            AdmissionStatus.RUNTIME_COMPATIBLE,
            AdmissionStatus.REAL_SEARCH_PASSED,
            AdmissionStatus.REAL_RESOLVE_PASSED,
            AdmissionStatus.REAL_AUDIO_RESPONSE_PASSED,
            AdmissionStatus.REAL_PLAYBACK_PASSED,
            AdmissionStatus.DEFAULT_ELIGIBLE,
        )
        chain.zipWithNext { lower, higher ->
            val lowerRequired = AdmissionPolicy.requiredEvidence(lower)
            val higherRequired = AdmissionPolicy.requiredEvidence(higher)
            assertTrue(
                lowerRequired.all { it in higherRequired },
                "$higher 的要求必须包含 $lower 的全部要求，否则等于放宽",
            )
            assertTrue(higherRequired.size > lowerRequired.size, "$higher 必须比 $lower 多要求证据")
        }
    }
}
