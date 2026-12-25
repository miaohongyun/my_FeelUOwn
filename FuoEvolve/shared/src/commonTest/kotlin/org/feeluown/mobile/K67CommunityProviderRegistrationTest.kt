package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.sourceupdate.AdmissionStatus
import org.feeluown.mobile.sourceupdate.CommunityAdmissionLedger
import org.feeluown.mobile.sourceupdate.DefaultEligibilityEvaluator
import org.feeluown.mobile.sourceupdate.K67TargetProgressMatrix
import org.feeluown.mobile.sourceupdate.K67TargetStage
import org.feeluown.mobile.sourceupdate.K67Verification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.7：新增来源的生产注册、默认配置 v4 与 13 目标矩阵边界。
 *
 * 守四条边界：
 * 1. 只有完成本阶段桌面真实搜索 / 重取 / 音频响应 / 解码验收的来源才默认启用；
 * 2. 因上游限流未通过验收的来源只注册、不默认启用，不得占用默认搜索顺序；
 * 3. 13 个目标全部保留，历史准入状态不因替代实现被放宽；
 * 4. 新增中文内容来源必须如实标注只有民族器乐、没有中文人声。
 */
class K67CommunityProviderRegistrationTest {

    private val v4Ids = linkedSetOf(
        "changqing-internetarchive",
        "tongyi-wikimedia",
        "yuningxi-incompetech",
        "fish-music-openmusicarchive",
    )
    private val registeredOnlyIds = linkedSetOf("fish-music-openverse")
    private val previewId = "nianxin-preview"
    private val earlierIds = linkedSetOf(
        "changqing-independent", "changqing-fma",
        "stellarwave-independent", "yuanli-independent",
        "nianxin-scottbuckley", "qdy-opengameart",
    )

    @Test
    fun allK67ProvidersAreRegisteredInProductionComposition() {
        val ids = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        (v4Ids + registeredOnlyIds + previewId).forEach { id ->
            assertTrue(id in ids, "K6.7 声明的 Provider $id 必须注册：$ids")
        }
        assertEquals(v4Ids, PROVIDER_DEFAULTS_ADDED_IN_V4)
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION)
    }

    @Test
    fun onlyVerifiedK67ProvidersAreDefaultEnabledAndOrderedAfterEarlierOnes() {
        v4Ids.forEach { id ->
            assertTrue(id in K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS, "$id 移出默认启用集但保留手动开启")
            assertTrue(id !in DEFAULT_ENABLED_PROVIDER_IDS, "K6.24 CC 源不默认启用")
            assertTrue(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 必须保留默认搜索顺序")
        }
        registeredOnlyIds.forEach { id ->
            assertFalse(id in DEFAULT_ENABLED_PROVIDER_IDS, "$id 未通过验收，不得默认启用")
            assertFalse(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 不得占用默认搜索顺序")
            assertFalse(id in PROVIDER_DEFAULTS_ADDED_IN_V4, "$id 不得进入 v4 迁移新增集合")
        }
        assertFalse(previewId in DEFAULT_ENABLED_PROVIDER_IDS, "30 秒试听不是完整播放，不默认启用")
        assertEquals(4, DEFAULT_ENABLED_PROVIDER_IDS.size, "K6.24 收敛为 4 个中文有效来源")

        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val orderedEarlier = earlierIds.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }
        val orderedV4 = v4Ids.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }
        assertEquals(
            listOf(
                "changqing-independent", "stellarwave-independent", "yuanli-independent",
                "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
            ),
            orderedEarlier,
        )
        assertEquals(
            listOf(
                "changqing-internetarchive", "tongyi-wikimedia",
                "yuningxi-incompetech", "fish-music-openmusicarchive",
            ),
            orderedV4,
        )
        assertTrue(
            orderedEarlier.maxOf { orderIndex.getValue(it) } < orderedV4.minOf { orderIndex.getValue(it) },
            "K6.7 新增默认源必须排在既有默认源之后",
        )
    }

    @Test
    fun k67FactoriesCreateDistinctProvidersWithDistinctDisplayNames() {
        val http = ProviderHttpClient()
        val credentials = InMemoryProviderCredentialStore()
        val factories = ProviderComposition.createProviderFactories(
            http = http,
            credentials = credentials,
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val namesById = (v4Ids + registeredOnlyIds).associateWith { id ->
            val factory = factories[id]
            assertNotNull(factory, "缺少工厂：$id")
            val provider = factory()
            assertEquals(id, provider.id)
            provider.name
        }
        assertEquals(namesById.size, namesById.values.toSet().size, "不同 Provider 必须使用不同展示名")
        assertTrue(namesById.getValue("yuningxi-incompetech").contains("玉宁熙替代"))
        assertTrue(namesById.getValue("yuningxi-incompetech").contains("Incompetech"))
        assertTrue(namesById.getValue("fish-music-openmusicarchive").contains("Fish-Music 替代"))
        assertTrue(namesById.getValue("fish-music-openmusicarchive").contains("Open Music Archive"))
        assertTrue(namesById.getValue("changqing-internetarchive").contains("长青中文增强"))
        assertTrue(namesById.getValue("tongyi-wikimedia").contains("统一音乐源替代"))
        assertTrue(namesById.getValue("fish-music-openverse").contains("Openverse"))
        assertTrue(
            namesById.getValue("fish-music-openmusicarchive") != namesById.getValue("fish-music-openverse"),
            "同一目标下两个来源必须使用不同展示名，不把聚合器冒充独立曲库",
        )
    }

    @Test
    fun k67MatrixMatchesCodeDefaultsAndComposition() {
        assertEquals(13, K67TargetProgressMatrix.TARGET_COUNT)
        assertEquals(13, K67TargetProgressMatrix.records.size)
        assertEquals(
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4,
            K67TargetProgressMatrix.defaultEnabledProviderIds(),
        )
        assertEquals(
            K67TargetProgressMatrix.defaultEnabledProviderIds() + previewId + registeredOnlyIds,
            K67TargetProgressMatrix.registeredProviderIds(),
        )
        assertEquals(8, K67TargetProgressMatrix.implementedTargetCount())
        assertEquals(0, K67TargetProgressMatrix.registeredNotDefaultRecords().size)
        assertEquals(5, K67TargetProgressMatrix.incompleteRecords().size)
        val compositionIds = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        assertTrue(
            compositionIds.containsAll(K67TargetProgressMatrix.registeredProviderIds()),
            "矩阵声明的已注册 Provider 必须真实存在于生产组合",
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(K67TargetProgressMatrix.defaultEnabledProviderIds()),
            "K6.7 历史默认源保留默认顺序，便于用户显式开启")
        assertTrue(K67TargetProgressMatrix.defaultEnabledProviderIds().none { it in DEFAULT_ENABLED_PROVIDER_IDS },
            "K6.24 收敛后历史 CC 源移出新装默认启用集")
        assertFalse(previewId in K67TargetProgressMatrix.defaultEnabledProviderIds())
        assertTrue(registeredOnlyIds.none { it in K67TargetProgressMatrix.defaultEnabledProviderIds() })
    }

    @Test
    fun k67MatrixKeepsAllThirteenTargetsAndHistoricalAdmissionStatus() {
        val records = K67TargetProgressMatrix.records
        assertEquals(
            setOf(
                "changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy",
                "yuningxi", "molan", "xinghai", "suyin", "music-downloader-v6",
                "yiyin", "tongyi", "fish-music",
            ),
            records.map { it.targetId }.toSet(),
            "13 个目标一个都不能删",
        )
        records.forEach { record ->
            assertEquals(
                CommunityAdmissionLedger.statusOf(record.historicalCandidateId),
                record.historicalStatus,
                "${record.targetId} 历史准入状态必须与台账一致",
            )
        }
        assertEquals(
            setOf("changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy", "yuningxi", "fish-music", "tongyi"),
            records.filter { it.stage == K67TargetStage.DEFAULT_ENABLED }.map { it.targetId }.toSet(),
        )
        assertTrue(
            records.none { it.stage == K67TargetStage.REGISTERED_NOT_DEFAULT },
            "K6.7 没有整目标停留在仅注册状态：未通过验收的 Openverse 挂在 fish-music 目标下单独标注",
        )
        assertEquals(
            setOf("molan", "xinghai", "suyin", "music-downloader-v6", "yiyin"),
            records.filter { it.stage == K67TargetStage.NOT_IMPLEMENTED }.map { it.targetId }.toSet(),
        )
        assertEquals(AdmissionStatus.STATIC_NEEDS_REVIEW, CommunityAdmissionLedger.statusOf("yiyin"))
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty(), "历史候选默认资格仍为空")
        assertTrue(DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty(), "默认可执行集合仍为空")
    }

    @Test
    fun k67DefaultEnabledRecordsNeverClaimDeviceOrMainlandEvidence() {
        K67TargetProgressMatrix.records
            .filter { it.stage == K67TargetStage.DEFAULT_ENABLED }
            .forEach { record ->
                assertTrue(record.providerIds.isNotEmpty())
                assertTrue(record.defaultEnabledProviderIds.isNotEmpty())
                assertTrue(record.defaultEnabledProviderIds.all { it in record.providerIds })
                assertTrue(record.independentSources.isNotEmpty())
                assertTrue(record.blockers.isEmpty())
                K67Verification.entries
                    .filter { it != K67Verification.ANDROID_PLAYER && it != K67Verification.MAINLAND_NETWORK }
                    .forEach { level ->
                        assertTrue(level in record.verification, "${record.targetId} 缺少 $level 证据")
                    }
                assertFalse(K67Verification.ANDROID_PLAYER in record.verification, "不得声称真机/模拟器播放验收")
                assertFalse(K67Verification.MAINLAND_NETWORK in record.verification, "不得声称中国大陆网络验收")
            }
        // 本阶段明确禁止设备播放测试，所有记录都不得写入设备或大陆网络证据。
        K67TargetProgressMatrix.records.forEach { record ->
            assertFalse(K67Verification.ANDROID_PLAYER in record.verification)
            assertFalse(K67Verification.MAINLAND_NETWORK in record.verification)
        }
    }

    @Test
    fun k67RegisteredOnlyProviderIsDocumentedButNotDefaultEnabled() {
        assertTrue(
            K67TargetProgressMatrix.registeredNotDefaultRecords().isEmpty(),
            "没有整目标处于仅注册状态",
        )
        val fish = assertNotNull(K67TargetProgressMatrix.byTargetId("fish-music"))
        assertTrue("fish-music-openverse" in fish.providerIds, "Openverse 已注册到 fish-music 目标")
        assertTrue("fish-music-openverse" !in fish.defaultEnabledProviderIds, "Openverse 未通过验收不得默认启用")
        assertTrue(fish.coverageNote.contains("result_count=0"), "必须如实记录 Openverse 匿名检索空结果")
        assertTrue(fish.coverageNote.contains("429"), "必须如实记录此前遇到的 HTTP 429 限流")
        assertTrue(fish.coverageNote.contains("只注册不默认启用"))
        // 所有记录都不得声称设备或大陆网络证据。
        K67TargetProgressMatrix.records.forEach { record ->
            assertFalse(K67Verification.ANDROID_PLAYER in record.verification)
            assertFalse(K67Verification.MAINLAND_NETWORK in record.verification)
        }
    }
}
