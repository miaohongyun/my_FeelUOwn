package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.sourceupdate.AdmissionStatus
import org.feeluown.mobile.sourceupdate.CommunityAdmissionLedger
import org.feeluown.mobile.sourceupdate.K65CommunityTargetMatrix
import org.feeluown.mobile.sourceupdate.K66TargetProgressMatrix
import org.feeluown.mobile.sourceupdate.K66TargetStage
import org.feeluown.mobile.sourceupdate.K66Verification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.6：三个新增独立替代 Provider 的生产注册、默认启用 v3 迁移与 13 目标矩阵边界。
 *
 * 守三条边界：
 * 1. 只有完成真实搜索 / 重取 / 音频响应并进入生产组合的来源才能默认启用；
 * 2. 30 秒试听仍独立保留、不默认启用，不得冒充完整曲目；
 * 3. 未实现的 8 个目标保留在矩阵中，不创建空壳 Provider，历史准入状态不因替代实现被放宽。
 */
class K66CommunityProviderRegistrationTest {

    private val k66Ids = linkedSetOf(
        "changqing-fma",
        "nianxin-scottbuckley",
        "qdy-opengameart",
    )
    private val previewId = "nianxin-preview"
    private val k65Ids = linkedSetOf(
        "changqing-independent",
        "stellarwave-independent",
        "yuanli-independent",
    )
    private val expectedImplementedIds = k65Ids + k66Ids
    private val expectedRegisteredIds = expectedImplementedIds + previewId

    @Test
    fun allK66ProvidersAreRegisteredInProductionComposition() {
        val ids = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        k66Ids.forEach { id -> assertTrue(id in ids, "K6.6 Provider $id 必须注册：$ids") }
        assertTrue(previewId in ids, "30 秒试听必须继续保留注册")
        expectedRegisteredIds.forEach { id -> assertTrue(id in ids, "$id 必须注册") }
    }

    @Test
    fun k66ProvidersAreDefaultEnabledAndOrderedAfterK65Providers() {
        k66Ids.forEach { id ->
            assertTrue(id in K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS, "$id 移出默认启用集但保留手动开启")
            assertTrue(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 必须保留默认搜索顺序")
            assertTrue(id in PROVIDER_DEFAULTS_ADDED_IN_V3, "$id 必须保留 v3 迁移新增集合")
        }
        assertEquals(k66Ids, PROVIDER_DEFAULTS_ADDED_IN_V3)
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(k65Ids))
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(k66Ids))
        assertTrue(k65Ids.none { it in DEFAULT_ENABLED_PROVIDER_IDS }, "K6.24 CC 源不默认启用")
        assertTrue(k66Ids.none { it in DEFAULT_ENABLED_PROVIDER_IDS }, "K6.24 CC 源不默认启用")
        assertFalse(previewId in DEFAULT_ENABLED_PROVIDER_IDS, "30 秒试听不是完整播放，不默认启用")
        assertFalse(previewId in DEFAULT_PROVIDER_ORDER_IDS, "未默认启用的试听源不占用默认搜索顺序")
        assertFalse(previewId in PROVIDER_DEFAULTS_ADDED_IN_V3)
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION)

        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val orderedK65 = k65Ids.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }
        val orderedK66 = k66Ids.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }
        assertEquals(listOf("changqing-independent", "stellarwave-independent", "yuanli-independent"), orderedK65)
        assertEquals(listOf("changqing-fma", "nianxin-scottbuckley", "qdy-opengameart"), orderedK66)
        assertTrue(
            orderedK65.maxOf { orderIndex.getValue(it) } < orderedK66.minOf { orderIndex.getValue(it) },
            "K6.6 新增来源必须排在 K6.5 默认源之后，避免抢占既有顺序",
        )
    }

    @Test
    fun factoriesCreateProvidersWithDistinctSourcesAndDisplayNames() {
        val http = ProviderHttpClient()
        val credentials = InMemoryProviderCredentialStore()
        val factories = ProviderComposition.createProviderFactories(
            http = http,
            credentials = credentials,
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val namesById = (expectedImplementedIds + previewId).associateWith { id ->
            val factory = factories[id]
            assertNotNull(factory, "缺少工厂：$id")
            val provider = factory()
            assertEquals(id, provider.id)
            provider.name
        }
        assertTrue(namesById.getValue("changqing-fma").contains("长青替代"))
        assertTrue(namesById.getValue("changqing-fma").contains("Free Music Archive"))
        assertTrue(namesById.getValue("nianxin-scottbuckley").contains("念心替代"))
        assertTrue(namesById.getValue("nianxin-scottbuckley").contains("Scott Buckley"))
        assertTrue(namesById.getValue("qdy-opengameart").contains("全豆要替代"))
        assertTrue(namesById.getValue("qdy-opengameart").contains("OpenGameArt"))
        assertTrue(namesById.getValue("nianxin-preview").contains("30 秒试听"))
        assertEquals(
            namesById.size,
            namesById.values.toSet().size,
            "不同 Provider 必须使用不同展示名，不把开放曲库冒充商业原曲库",
        )
        assertTrue(namesById.getValue("changqing-fma") != namesById.getValue("changqing-independent"))
        assertTrue(namesById.getValue("nianxin-scottbuckley") != namesById.getValue("nianxin-preview"))
    }

    @Test
    fun matrixMatchesCodeDefaultsAndComposition() {
        assertEquals(13, K66TargetProgressMatrix.TARGET_COUNT)
        assertEquals(13, K66TargetProgressMatrix.records.size)
        assertEquals(expectedImplementedIds, K66TargetProgressMatrix.defaultEnabledProviderIds())
        assertEquals(expectedRegisteredIds, K66TargetProgressMatrix.registeredProviderIds())
        assertEquals(5, K66TargetProgressMatrix.implementedTargetCount())
        assertEquals(8, K66TargetProgressMatrix.incompleteRecords().size)
        val compositionIds = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        assertTrue(
            compositionIds.containsAll(K66TargetProgressMatrix.registeredProviderIds()),
            "矩阵里声明的已注册 Provider 必须真实存在于生产组合",
        )
        assertEquals(
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3,
            K66TargetProgressMatrix.defaultEnabledProviderIds(),
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(K66TargetProgressMatrix.defaultEnabledProviderIds()))
        assertFalse(
            previewId in K66TargetProgressMatrix.defaultEnabledProviderIds(),
            "试听 Provider 不得出现在默认启用集合中",
        )
    }

    @Test
    fun matrixKeepsAllThirteenTargetsAndHistoricalAdmissionStatus() {
        val records = K66TargetProgressMatrix.records
        assertEquals(
            setOf(
                "changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy",
                "yuningxi", "molan", "xinghai", "suyin", "music-downloader-v6",
                "yiyin", "tongyi", "fish-music",
            ),
            records.map { it.targetId }.toSet(),
            "13 个目标一个都不能删",
        )
        assertEquals(13, records.map { it.targetId }.toSet().size)
        assertEquals(13, records.map { it.displayName }.toSet().size)
        records.forEach { record ->
            assertEquals(
                CommunityAdmissionLedger.statusOf(record.historicalCandidateId),
                record.historicalStatus,
                "${record.targetId} 历史准入状态必须与台账一致，不得因替代实现被放宽",
            )
            assertTrue(record.historicalCandidateId in K65CommunityTargetMatrix.records.mapNotNull { it.historicalCandidateId })
        }
        assertEquals(
            setOf("changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy"),
            records.filter { it.stage == K66TargetStage.DEFAULT_ENABLED }.map { it.targetId }.toSet(),
        )
        // 历史 BLOCKED 的目标不会因为有了合法替代实现就变成可执行历史脚本。
        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("changqing"))
        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("stellarwave"))
        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("qdy"))
        assertEquals(AdmissionStatus.STATIC_NEEDS_REVIEW, CommunityAdmissionLedger.statusOf("yiyin"))
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty(), "历史候选默认资格仍为空")
    }

    @Test
    fun defaultEnabledRecordsCarryOnlyVerifiedEvidenceWithoutDeviceClaims() {
        val enabled = K66TargetProgressMatrix.records.filter { it.stage == K66TargetStage.DEFAULT_ENABLED }
        enabled.forEach { record ->
            assertTrue(record.providerIds.isNotEmpty(), "${record.targetId} 已实现必须有真实 Provider")
            assertTrue(record.defaultEnabledProviderIds.isNotEmpty(), "${record.targetId} 默认启用集合不能为空")
            assertTrue(record.defaultEnabledProviderIds.all { it in record.providerIds })
            assertTrue(record.independentSources.isNotEmpty(), "${record.targetId} 必须声明独立来源")
            assertTrue(record.blockers.isEmpty(), "${record.targetId} 默认启用不应有未实现阻塞项")
            assertTrue(record.coverageNote.isNotBlank())
            assertTrue(record.nextStep.isNotBlank())
            K66Verification.entries
                .filter { it != K66Verification.ANDROID_PLAYER && it != K66Verification.MAINLAND_NETWORK }
                .forEach { level ->
                    assertTrue(level in record.verification, "${record.targetId} 缺少 $level 证据")
                }
            assertFalse(
                K66Verification.ANDROID_PLAYER in record.verification,
                "${record.targetId} 尚无真机/模拟器播放验收，不得声称 ANDROID_PLAYER",
            )
            assertFalse(
                K66Verification.MAINLAND_NETWORK in record.verification,
                "${record.targetId} 尚无中国大陆网络验收，不得声称 MAINLAND_NETWORK",
            )
        }
    }

    @Test
    fun notImplementedTargetsHaveNoShellProviderOrDefaultEligibility() {
        val missing = K66TargetProgressMatrix.incompleteRecords()
        assertEquals(8, missing.size)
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
    fun noTwoTargetsShareProviderOrSourceAndNoJamendoReuse() {
        val allProviders = K66TargetProgressMatrix.records.flatMap { it.providerIds }
        assertEquals(allProviders.size, allProviders.toSet().size, "不同目标不得复用同一个 Provider ID")
        val allSources = K66TargetProgressMatrix.records.flatMap { it.independentSources }
        assertEquals(allSources.size, allSources.toSet().size, "不同目标不得共享同一个曲库来源")
        allSources.forEach { source ->
            assertFalse(source.contains("jamendo", ignoreCase = true), "不得再把 Jamendo 作为新目标来源")
        }
        // 长青的 Audius 与 FMA 必须是两个独立来源，不是同一曲库换名。
        val changqing = assertNotNull(K66TargetProgressMatrix.byTargetId("changqing"))
        assertEquals(2, changqing.independentSources.size)
        assertEquals(2, changqing.providerIds.size)
        assertTrue(changqing.independentSources.any { it.contains("Audius") })
        assertTrue(changqing.independentSources.any { it.contains("Free Music Archive") })
    }

    @Test
    fun stellarwaveHistoricalScriptLicenseConflictIsSeparateFromTrackLicense() {
        // 历史脚本仓库的许可证冲突属于历史候选证据链，不能与 ccMixter 曲目级 CC 许可混写。
        val stellarwave = assertNotNull(K66TargetProgressMatrix.byTargetId("stellarwave"))
        assertEquals(AdmissionStatus.STATIC_BLOCKED, stellarwave.historicalStatus)
        assertTrue(stellarwave.independentSources.single().contains("ccMixter"))
        assertTrue(stellarwave.providerIds == listOf("stellarwave-independent"))
        assertFalse(stellarwave.coverageNote.contains("GPL", ignoreCase = true))
        assertFalse(stellarwave.coverageNote.contains("MIT", ignoreCase = true))
        assertTrue(stellarwave.coverageNote.contains("不覆盖星澜历史商业曲库"))
        // 念心同时保留完整曲目与 30 秒试听两个独立 Provider，试听不进入默认集合。
        val nianxin = assertNotNull(K66TargetProgressMatrix.byTargetId("nianxin"))
        assertEquals(listOf("nianxin-scottbuckley", "nianxin-preview"), nianxin.providerIds)
        assertEquals(listOf("nianxin-scottbuckley"), nianxin.defaultEnabledProviderIds)
        assertEquals(K66TargetStage.DEFAULT_ENABLED, nianxin.stage)
    }
}
