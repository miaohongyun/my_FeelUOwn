package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.2.1 默认启用资格测试。
 *
 * 一句话：**现在没有任何候选配进默认执行列表**，而且这个「没有」是被测试钉住的，
 * 不是靠人记得。
 */
class DefaultEligibilityTest {

    @Test
    fun noCandidateIsEligible() {
        val all = DefaultEligibilityEvaluator.evaluateAll()
        assertEquals(13, all.size)
        assertTrue(all.none { it.eligible }, "本阶段不得有候选满足全部 13 项")
    }

    @Test
    fun defaultExecutableIdsIsEmpty() {
        assertTrue(
            DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty(),
            "默认执行列表必须为空：${DefaultEligibilityEvaluator.defaultExecutableIds()}",
        )
    }

    @Test
    fun everyCandidateMissesOriginLicenseAndDomainReview() {
        DefaultEligibilityEvaluator.evaluateAll().forEach { eligibility ->
            listOf(
                DefaultRequirement.VERIFIABLE_ORIGIN,
                DefaultRequirement.LICENSE_FOR_APP_USE,
                DefaultRequirement.ALL_HOSTS_INDEPENDENTLY_REVIEWED,
            ).forEach { requirement ->
                assertTrue(
                    requirement in eligibility.missing,
                    "${eligibility.candidateId} 缺 ${requirement.name} 却没被列出来",
                )
            }
            // 没人有真实播放证据，这一项谁都不该满足。
            assertTrue(DefaultRequirement.REAL_PLAYBACK_PASSED in eligibility.missing)
        }
    }

    @Test
    fun missingListFollowsDeclarationOrder() {
        val eligibility = DefaultEligibilityEvaluator.evaluate("yiyin")
        assertEquals(
            eligibility.missing.sortedBy { it.ordinal },
            eligibility.missing,
            "缺失项必须按枚举声明顺序输出，报告才好对照",
        )
    }

    @Test
    fun selectionOnlyIncludesEligibleProviders() {
        val selection = DefaultProviderSelectionPolicy.select(
            ProviderSelectionInput(
                eligibleProviderIds = emptySet(),
                userDisabledProviderIds = emptySet(),
            ),
        )
        assertTrue(selection.executableIds.isEmpty(), "没有合格候选时不得有任何可执行来源")

        val withEligible = DefaultProviderSelectionPolicy.select(
            ProviderSelectionInput(
                eligibleProviderIds = setOf("b", "a"),
                userDisabledProviderIds = emptySet(),
            ),
        )
        assertEquals(listOf("a", "b"), withEligible.executableIds, "合格来源按 id 排序输出")
    }

    @Test
    fun userDisabledIsNeverRestored() {
        val selection = DefaultProviderSelectionPolicy.select(
            ProviderSelectionInput(
                eligibleProviderIds = setOf("a", "b"),
                userDisabledProviderIds = setOf("a"),
            ),
        )
        assertEquals(listOf("b"), selection.executableIds, "用户关掉的不得自动回来")
        assertTrue(
            selection.rejected["a"]?.contains("用户显式关闭") == true,
            "必须写明拒绝原因：${selection.rejected}",
        )
    }

    @Test
    fun remoteCatalogCannotAddExecutable() {
        val selection = DefaultProviderSelectionPolicy.select(
            ProviderSelectionInput(
                eligibleProviderIds = emptySet(),
                userDisabledProviderIds = emptySet(),
                remoteCatalogProviderIds = setOf("evil-source", "lxscript"),
            ),
        )
        assertTrue(selection.executableIds.isEmpty(), "远端清单不能改变默认执行列表")
        assertTrue(selection.rejected.containsKey("evil-source"))
        assertTrue(selection.rejected.containsKey("lxscript"))
    }

    @Test
    fun previouslyEnabledIsNotInherited() {
        val selection = DefaultProviderSelectionPolicy.select(
            ProviderSelectionInput(
                eligibleProviderIds = setOf("a"),
                userDisabledProviderIds = emptySet(),
                previouslyEnabledProviderIds = setOf("a", "legacy"),
            ),
        )
        assertEquals(listOf("a"), selection.executableIds, "历史启用状态不能扩大可执行列表")
        assertTrue(selection.rejected["legacy"]?.contains("不继承") == true)
    }

    @Test
    fun emptyInputIsSafe() {
        val selection = DefaultProviderSelectionPolicy.select(
            ProviderSelectionInput(
                eligibleProviderIds = emptySet(),
                userDisabledProviderIds = emptySet(),
            ),
        )
        assertTrue(selection.executableIds.isEmpty())
        assertTrue(selection.rejected.isEmpty(), "没有任何输入时不应编造拒绝原因")
    }

    @Test
    fun currentEligibilityYieldsNoExecutableProvider() {
        val selection = DefaultProviderSelectionPolicy.selectFromCurrentEligibility(
            userDisabledProviderIds = emptySet(),
            remoteCatalogProviderIds = setOf("lxscript", "community-any"),
        )
        assertTrue(
            selection.executableIds.isEmpty(),
            "用真实资格结果算出来的可执行列表必须为空：${selection.executableIds}",
        )
        assertTrue(selection.rejected.keys.containsAll(setOf("lxscript", "community-any")))
    }

    @Test
    fun closestCandidatesAreOrderedByGap() {
        val closest = DefaultEligibilityEvaluator.closestCandidates(3)
        assertEquals(3, closest.size)
        assertEquals(
            closest.map { it.missing.size }.sorted(),
            closest.map { it.missing.size },
            "必须按缺口数量升序",
        )
        assertFalse(closest.first().eligible, "缺口最少的也还不合格")
    }

    @Test
    fun eligibilityIsConsistentWithAdmissionStatus() {
        // 资格与准入状态不能互相矛盾：有资格的必须正好是 DEFAULT_ELIGIBLE。
        CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.forEach { id ->
            val eligible = DefaultEligibilityEvaluator.evaluate(id).eligible
            val status = CommunityAdmissionLedger.statusOf(id)
            assertEquals(
                status == AdmissionStatus.DEFAULT_ELIGIBLE,
                eligible,
                "$id 的资格结论与准入状态 $status 不一致",
            )
        }
    }
}
