package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.7：13 个目标进展矩阵必须完整、证据分层、默认集与代码一致，且历史准入状态不被放宽。 */
class K67TargetProgressMatrixTest {

    private val records = K67TargetProgressMatrix.records

    private val expectedDefaultIds = setOf(
        "changqing-independent", "changqing-fma", "changqing-internetarchive",
        "stellarwave-independent", "yuanli-independent",
        "nianxin-scottbuckley", "qdy-opengameart",
        "yuningxi-incompetech", "fish-music-openmusicarchive",
        "tongyi-wikimedia",
    )
    private val expectedRegisteredOnlyIds = setOf(
        "nianxin-preview",
        "fish-music-openverse",
    )

    @Test
    fun matrixKeepsAllThirteenTargets() {
        assertEquals(13, records.size)
        assertEquals(K67TargetProgressMatrix.TARGET_COUNT, records.size)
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
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty(), "历史候选默认资格仍为空")
        assertTrue(DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty(), "默认可执行集合仍为空")
    }

    @Test
    fun defaultEnabledRecordsHaveDesktopVerifiedEvidenceButNoDeviceClaims() {
        val enabled = records.filter { it.stage == K67TargetStage.DEFAULT_ENABLED }
        assertEquals(8, enabled.size)
        assertEquals(
            setOf(
                "changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy",
                "yuningxi", "fish-music", "tongyi",
            ),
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
            assertTrue(record.networkEvidence.isNotBlank(), "${record.targetId} 必须标注真实网络取证方式")
            K67Verification.entries
                .filter { it != K67Verification.ANDROID_PLAYER && it != K67Verification.MAINLAND_NETWORK }
                .forEach { level ->
                    assertTrue(level in record.verification, "${record.targetId} 缺少 $level 证据")
                }
            assertFalse(K67Verification.ANDROID_PLAYER in record.verification, "不得声称设备播放验收")
            assertFalse(K67Verification.MAINLAND_NETWORK in record.verification, "不得声称中国大陆网络验收")
        }
    }

    @Test
    fun registeredNotDefaultRecordsIsEmptyAndProxyEvidenceIsLabeledHonestly() {
        assertTrue(K67TargetProgressMatrix.registeredNotDefaultRecords().isEmpty())
        val changqing = assertNotNull(K67TargetProgressMatrix.byTargetId("changqing"))
        assertTrue(changqing.networkEvidence.contains("本机直连"))
        assertTrue(changqing.networkEvidence.contains("本机代理"), "IA 经代理取证必须如实标注")
        val tongyi = assertNotNull(K67TargetProgressMatrix.byTargetId("tongyi"))
        assertEquals(K67TargetStage.DEFAULT_ENABLED, tongyi.stage)
        assertEquals("本机代理（remote=127.0.0.1）", tongyi.networkEvidence, "Wikimedia 只经代理验证，不得写成直连")
        assertTrue(tongyi.coverageNote.contains("不得写成直连"))
        listOf("stellarwave", "yuanli-decompiled", "nianxin", "qdy", "yuningxi").forEach { id ->
            val record = assertNotNull(K67TargetProgressMatrix.byTargetId(id))
            assertEquals("本机直连", record.networkEvidence, "$id 应为本机直连证据")
        }
    }

    @Test
    fun notImplementedTargetsHaveNoShellOrDefaultEligibility() {
        val missing = K67TargetProgressMatrix.incompleteRecords()
        assertEquals(5, missing.size)
        assertEquals(
            setOf("molan", "xinghai", "suyin", "music-downloader-v6", "yiyin"),
            missing.map { it.targetId }.toSet(),
        )
        missing.forEach { record ->
            assertTrue(record.providerIds.isEmpty(), "${record.targetId} 未实现不得创建空壳 Provider")
            assertTrue(record.defaultEnabledProviderIds.isEmpty(), "${record.targetId} 未实现不得默认启用")
            assertTrue(record.independentSources.isEmpty(), "${record.targetId} 未实现不得声明来源")
            assertTrue(record.verification.isEmpty())
            assertTrue(record.blockers.isNotEmpty(), "${record.targetId} 必须写明阻塞原因")
            assertTrue(record.nextStep.isNotBlank())
        }
    }

    @Test
    fun defaultEnabledProviderIdsMatchV2V3V4Defaults() {
        assertEquals(expectedDefaultIds, K67TargetProgressMatrix.defaultEnabledProviderIds())
        assertEquals(
            expectedDefaultIds + expectedRegisteredOnlyIds,
            K67TargetProgressMatrix.registeredProviderIds(),
        )
        assertEquals(8, K67TargetProgressMatrix.implementedTargetCount())
        assertEquals(5, K67TargetProgressMatrix.pendingRecords().size)
        assertTrue(
            K67TargetProgressMatrix.implementedTargetCount() +
                K67TargetProgressMatrix.pendingRecords().size == 13,
        )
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
        val changqing = assertNotNull(K67TargetProgressMatrix.byTargetId("changqing"))
        assertEquals(3, changqing.independentSources.size)
        assertTrue(changqing.independentSources.any { it.contains("Audius") })
        assertTrue(changqing.independentSources.any { it.contains("Free Music Archive") })
        assertTrue(changqing.independentSources.any { it.contains("Internet Archive") })
        assertTrue("changqing-internetarchive" in changqing.defaultEnabledProviderIds)
    }

    @Test
    fun newTargetsDeclareChineseInstrumentCoverageHonestly() {
        val yuningxi = assertNotNull(K67TargetProgressMatrix.byTargetId("yuningxi"))
        assertTrue(yuningxi.independentSources.single().contains("Incompetech"))
        assertTrue(yuningxi.coverageNote.contains("无中文人声"), "Incompetech 只有中国民族器乐，不得写成中文人声曲库")
        assertTrue(yuningxi.coverageNote.contains("古筝"))
        val fish = assertNotNull(K67TargetProgressMatrix.byTargetId("fish-music"))
        assertEquals(listOf("fish-music-openmusicarchive"), fish.defaultEnabledProviderIds)
        assertTrue("fish-music-openverse" in fish.providerIds)
        assertTrue(fish.coverageNote.contains("不含中文曲目"), "Open Music Archive 不含中文，不得包装成中文曲库")
        assertTrue(fish.coverageNote.contains("result_count=0"), "Openverse 空结果阻塞必须如实记录")
        assertTrue(fish.coverageNote.contains("429"), "Openverse 此前 429 限流必须如实记录")
        val tongyi = assertNotNull(K67TargetProgressMatrix.byTargetId("tongyi"))
        assertEquals(K67TargetStage.DEFAULT_ENABLED, tongyi.stage)
        assertEquals(listOf("tongyi-wikimedia"), tongyi.defaultEnabledProviderIds)
        assertTrue(tongyi.coverageNote.contains("Public domain"))
    }
}
