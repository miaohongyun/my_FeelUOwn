package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.6：13 个目标进展矩阵必须完整、互不冒充、证据分层且与历史准入台账一致。 */
class K66TargetProgressMatrixTest {

    private val records = K66TargetProgressMatrix.records

    @Test
    fun matrixKeepsAllThirteenTargets() {
        assertEquals(13, records.size)
        assertEquals(K66TargetProgressMatrix.TARGET_COUNT, records.size)
        assertEquals(
            setOf(
                "changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy",
                "yuningxi", "molan", "xinghai", "suyin", "music-downloader-v6",
                "yiyin", "tongyi", "fish-music",
            ),
            records.map { it.targetId }.toSet(),
            "13 个目标一个都不能删",
        )
        assertEquals(13, records.map { it.targetId }.toSet().size, "目标 ID 不得重复")
        assertEquals(13, records.map { it.displayName }.toSet().size, "展示名称不得重复")
    }

    @Test
    fun historicalStatusMatchesAdmissionLedger() {
        records.forEach { record ->
            assertEquals(
                CommunityAdmissionLedger.statusOf(record.historicalCandidateId),
                record.historicalStatus,
                "${record.targetId} 历史状态必须与准入台账一致",
            )
        }
        assertTrue(
            CommunityAdmissionLedger.defaultEligibleIds().isEmpty(),
            "历史候选默认资格仍为空，替代实现不改变历史脚本准入状态",
        )
        assertTrue(
            DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty(),
            "默认可执行集合仍为空",
        )
    }

    @Test
    fun defaultEnabledRecordsHaveVerifiedEvidenceButNoDeviceClaims() {
        val enabled = records.filter { it.stage == K66TargetStage.DEFAULT_ENABLED }
        assertEquals(5, enabled.size)
        assertEquals(
            setOf("changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy"),
            enabled.map { it.targetId }.toSet(),
        )
        enabled.forEach { record ->
            assertTrue(record.providerIds.isNotEmpty(), "${record.targetId} 默认启用必须有真实 Provider")
            assertTrue(record.defaultEnabledProviderIds.isNotEmpty(), "${record.targetId} 默认集合不能为空")
            assertTrue(record.defaultEnabledProviderIds.all { it in record.providerIds })
            assertTrue(record.independentSources.isNotEmpty(), "${record.targetId} 必须声明独立来源")
            assertTrue(record.blockers.isEmpty(), "${record.targetId} 默认启用不应有阻塞项")
            assertTrue(record.coverageNote.isNotBlank())
            assertTrue(record.nextStep.isNotBlank())
            assertTrue(K66Verification.MOCK_TESTS in record.verification)
            assertTrue(K66Verification.REAL_SEARCH in record.verification)
            assertTrue(K66Verification.REAL_URL_RESOLVE in record.verification)
            assertTrue(K66Verification.REAL_AUDIO_RESPONSE in record.verification)
            assertTrue(K66Verification.REAL_DECODE in record.verification)
            assertFalse(
                K66Verification.ANDROID_PLAYER in record.verification,
                "${record.targetId} 尚无设备播放验收，不得写入 ANDROID_PLAYER",
            )
            assertFalse(
                K66Verification.MAINLAND_NETWORK in record.verification,
                "${record.targetId} 尚无中国大陆网络验收，不得写入 MAINLAND_NETWORK",
            )
        }
    }

    @Test
    fun notImplementedTargetsHaveNoShellOrDefaultEligibility() {
        val missing = records.filter { it.stage == K66TargetStage.NOT_IMPLEMENTED }
        assertEquals(8, missing.size)
        assertEquals(missing, K66TargetProgressMatrix.incompleteRecords())
        missing.forEach { record ->
            assertTrue(record.providerIds.isEmpty(), "${record.targetId} 未实现不得创建空壳 Provider")
            assertTrue(record.defaultEnabledProviderIds.isEmpty(), "${record.targetId} 未实现不得默认启用")
            assertTrue(record.independentSources.isEmpty(), "${record.targetId} 未实现不得声明来源")
            assertTrue(record.verification.isEmpty())
            assertTrue(record.blockers.isNotEmpty(), "${record.targetId} 必须写明阻塞原因")
            assertTrue(record.nextStep.isNotBlank())
        }
        assertTrue(records.none { it.stage == K66TargetStage.PARTIAL_PREVIEW_ONLY }, "试听已独立保留在念心目标下")
    }

    @Test
    fun previewProviderIsNeverInDefaultEnabledSet() {
        val nianxin = assertNotNull(K66TargetProgressMatrix.byTargetId("nianxin"))
        assertEquals(listOf("nianxin-scottbuckley", "nianxin-preview"), nianxin.providerIds)
        assertEquals(listOf("nianxin-scottbuckley"), nianxin.defaultEnabledProviderIds)
        assertFalse("nianxin-preview" in K66TargetProgressMatrix.defaultEnabledProviderIds())
        assertTrue("nianxin-preview" in K66TargetProgressMatrix.registeredProviderIds())
    }

    @Test
    fun noTwoTargetsShareProviderOrIndependentSource() {
        val providerIds = records.flatMap { it.providerIds }
        assertEquals(providerIds.size, providerIds.toSet().size, "不同目标不得复用同一个 Provider ID")
        val sources = records.flatMap { it.independentSources }
        assertEquals(sources.size, sources.toSet().size, "不同目标不得共享同一个曲库来源")
        sources.forEach { source ->
            assertFalse(source.contains("jamendo", ignoreCase = true), "不得再把 Jamendo 作为新目标来源")
        }
        val changqing = assertNotNull(K66TargetProgressMatrix.byTargetId("changqing"))
        assertEquals(2, changqing.independentSources.size)
        assertTrue(changqing.independentSources.any { it.contains("Audius") })
        assertTrue(changqing.independentSources.any { it.contains("Free Music Archive") })
    }

    @Test
    fun defaultEnabledProviderIdsMatchExpectedSixProviders() {
        assertEquals(
            setOf(
                "changqing-independent", "changqing-fma",
                "stellarwave-independent", "yuanli-independent",
                "nianxin-scottbuckley", "qdy-opengameart",
            ),
            K66TargetProgressMatrix.defaultEnabledProviderIds(),
        )
        assertEquals(
            K66TargetProgressMatrix.defaultEnabledProviderIds() + "nianxin-preview",
            K66TargetProgressMatrix.registeredProviderIds(),
        )
        assertEquals(5, K66TargetProgressMatrix.implementedTargetCount())
        assertTrue(K66TargetProgressMatrix.implementedTargetCount() + K66TargetProgressMatrix.incompleteRecords().size == 13)
    }
}
