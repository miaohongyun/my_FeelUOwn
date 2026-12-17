package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** K6.5：13 个目标矩阵必须完整、互不冒充、且与历史准入台账一致。 */
class K65CommunityTargetMatrixTest {

    private val records = K65CommunityTargetMatrix.records

    @Test
    fun matrixKeepsAllThirteenTargets() {
        assertEquals(13, records.size)
        assertEquals(K65CommunityTargetMatrix.TARGET_COUNT, records.size)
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
            val candidateId = assertNotNull(record.historicalCandidateId, "${record.targetId} 缺少历史候选 ID")
            assertEquals(
                CommunityAdmissionLedger.statusOf(candidateId),
                record.historicalStatus,
                "${record.targetId} 历史状态必须与准入台账一致",
            )
        }
    }

    @Test
    fun defaultEnabledRecordsHaveRealImplementationEvidence() {
        val enabled = records.filter { it.state == K65TargetState.DEFAULT_ENABLED }
        assertTrue(enabled.isNotEmpty(), "至少应有通过验收的默认启用实现")
        enabled.forEach { record ->
            assertNotNull(record.providerId, "${record.targetId} 默认启用必须有 Provider ID")
            assertNotNull(record.independentSource, "${record.targetId} 必须声明独立来源")
            assertTrue(record.defaultEligible, "${record.targetId} 默认启用必须 defaultEligible=true")
            assertTrue(record.blockers.isEmpty(), "${record.targetId} 默认启用不应有未实现阻塞项")
            assertTrue(record.implementationSummary.isNotBlank())
            assertTrue(K65VerificationLevel.REAL_SEARCH in record.verification)
            assertTrue(K65VerificationLevel.REAL_URL_RESOLVE in record.verification)
            assertTrue(K65VerificationLevel.REAL_AUDIO_RESPONSE in record.verification)
        }
        assertEquals(
            setOf("changqing-independent", "stellarwave-independent", "yuanli-independent"),
            K65CommunityTargetMatrix.defaultEnabledProviderIds(),
        )
    }

    @Test
    fun partialAndMissingTargetsNeverPretendToBeDefaultEligible() {
        records.filter { it.state != K65TargetState.DEFAULT_ENABLED }.forEach { record ->
            assertTrue(!record.defaultEligible, "${record.targetId} 未完成不得默认启用")
            assertTrue(record.blockers.isNotEmpty(), "${record.targetId} 未完成必须列出阻塞原因")
        }
        records.filter { it.state == K65TargetState.NOT_IMPLEMENTED }.forEach { record ->
            assertNull(record.providerId, "${record.targetId} 未实现不得创建空壳 Provider")
            assertNull(record.independentSource, "${record.targetId} 未实现不得声明来源")
            assertNull(record.providerDisplayName)
            assertTrue(record.verification.isEmpty())
        }
        val partial = records.filter { it.state == K65TargetState.REGISTERED_PARTIAL }
        assertTrue(partial.isNotEmpty())
        partial.forEach { record ->
            assertNotNull(record.providerId)
            assertTrue(record.blockers.isNotEmpty(), "部分实现必须说明缺口")
        }
    }

    @Test
    fun noTwoTargetsShareProviderOrSource() {
        val providerIds = records.mapNotNull { it.providerId }
        assertEquals(providerIds.size, providerIds.toSet().size, "不同目标不得复用同一个 Provider ID")
        val sources = records.mapNotNull { it.independentSource }
        assertEquals(sources.size, sources.toSet().size, "不同目标不得共享同一个曲库来源")
        records.mapNotNull { it.independentSource }.forEach { source ->
            assertTrue(!source.contains("jamendo", ignoreCase = true), "不得再把 Jamendo 作为新目标来源")
        }
    }
}
