package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.sourceupdate.AdmissionStatus
import org.feeluown.mobile.sourceupdate.CommunityAdmissionLedger
import org.feeluown.mobile.sourceupdate.DefaultEligibilityEvaluator
import org.feeluown.mobile.sourceupdate.K68TargetProgressMatrix
import org.feeluown.mobile.sourceupdate.K67TargetStage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.8：两个新增中文来源的生产注册、默认配置 v5 与 13 目标矩阵边界。
 *
 * 守五条边界：
 * 1. 只有完成桌面真实搜索/重取/Range/解码验收的来源才默认启用；
 * 2. 忆音中文流行与星海 78rpm 历史录音曲库内容/许可/检索语境互不相同，不是复制换名；
 * 3. 13 目标全部保留，历史准入状态不因替代实现被放宽，恒空准入不变；
 * 4. 用户关闭/全关/自定义集合语义不被 v5 迁移破坏；
 * 5. 下载许可仍 UNKNOWN 默认拒绝，未放行任何在线来源下载。
 */
class K68CommunityProviderRegistrationTest {

    private val v5Ids = linkedSetOf("yiyin-chinesepop", "xinghai-historical")

    @Test
    fun allK68ProvidersAreRegisteredInProductionComposition() {
        val ids = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        v5Ids.forEach { id -> assertTrue(id in ids, "K6.8 声明的 Provider $id 必须注册：$ids") }
        assertEquals(v5Ids, PROVIDER_DEFAULTS_ADDED_IN_V5)
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION)
    }

    @Test
    fun k68ProvidersRemainRegisteredButAreNotDefaultEnabledInK610() {
        v5Ids.forEach { id ->
            assertTrue(id !in DEFAULT_ENABLED_PROVIDER_IDS, "$id 权利隔离后真实可播放为 0，新安装不得默认启用")
            assertTrue(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 必须保留默认顺序，便于用户显式开启")
        }
        assertEquals(4, DEFAULT_ENABLED_PROVIDER_IDS.size, "K6.24 收敛为 4 个中文有效来源")
        assertEquals(24, DEFAULT_PROVIDER_ORDER_IDS.size)
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        assertEquals(listOf("yiyin-chinesepop", "xinghai-historical"), v5Ids.sortedBy { orderIndex[it] })
        val earlierMax = (DEFAULT_ENABLED_PROVIDER_IDS - v5Ids - PROVIDER_DEFAULTS_ADDED_IN_V6)
            .maxOf { orderIndex.getValue(it) }
        assertTrue(earlierMax < v5Ids.minOf { orderIndex.getValue(it) }, "K6.8 新增默认源必须排在既有默认源之后")
    }

    @Test
    fun k68FactoriesCreateDistinctProvidersAndNames() {
        val factories = ProviderComposition.createProviderFactories(
            http = ProviderHttpClient(),
            credentials = InMemoryProviderCredentialStore(),
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val names = v5Ids.associateWith { id ->
            val factory = factories[id]
            assertNotNull(factory, "缺少工厂：$id")
            val provider = factory()
            assertEquals(id, provider.id)
            provider.name
        }
        assertEquals(2, names.values.toSet().size, "两个新 Provider 必须使用不同展示名")
        assertTrue(names.getValue("yiyin-chinesepop").contains("忆音替代"))
        assertTrue(names.getValue("xinghai-historical").contains("星海音乐源替代"))
    }

    @Test
    fun k68MatrixKeepsAllTargetsAddsTwoAndDoesNotRelaxHistoricalAdmission() {
        val m = K68TargetProgressMatrix
        assertEquals(13, m.TARGET_COUNT)
        assertEquals(13, m.records.size)
        assertEquals(m.records.map { it.targetId }.toSet(), org.feeluown.mobile.sourceupdate.K67TargetProgressMatrix.records.map { it.targetId }.toSet())
        assertEquals(10, m.implementedTargetCount(), "K6.7 的 8 个 + K6.8 的忆音/星海 = 10 个目标默认启用")
        assertEquals(3, m.incompleteRecords().size, "墨澜/溯音/V6 仍未实现")
        assertEquals(0, m.registeredNotDefaultRecords().size)
        assertEquals(
            setOf("yiyin-chinesepop", "xinghai-historical"),
            m.defaultEnabledProviderIds() - org.feeluown.mobile.sourceupdate.K67TargetProgressMatrix.defaultEnabledProviderIds(),
        )
        assertEquals("yiyin", m.byTargetId("yiyin")?.targetId)
        assertEquals(K67TargetStage.DEFAULT_ENABLED, m.byTargetId("yiyin")?.stage)
        assertEquals(K67TargetStage.DEFAULT_ENABLED, m.byTargetId("xinghai")?.stage)
        assertEquals(K67TargetStage.NOT_IMPLEMENTED, m.byTargetId("molan")?.stage)
        assertEquals(K67TargetStage.NOT_IMPLEMENTED, m.byTargetId("suyin")?.stage)
        assertEquals(K67TargetStage.NOT_IMPLEMENTED, m.byTargetId("music-downloader-v6")?.stage)
        val compositionIds = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        assertTrue(compositionIds.containsAll(m.registeredProviderIds()))

        // 历史准入状态不被替代实现放宽。
        assertEquals(AdmissionStatus.STATIC_NEEDS_REVIEW, CommunityAdmissionLedger.statusOf("yiyin"))
        assertEquals(AdmissionStatus.SOURCE_NOT_FOUND, CommunityAdmissionLedger.statusOf("xinghai"))
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
        assertTrue(DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty())
    }

    @Test
    fun k68MatrixEvidenceNeverClaimsDeviceOrMainlandNetwork() {
        K68TargetProgressMatrix.records.forEach { record ->
            assertFalse(record.verification.contains(org.feeluown.mobile.sourceupdate.K67Verification.ANDROID_PLAYER))
            assertFalse(record.verification.contains(org.feeluown.mobile.sourceupdate.K67Verification.MAINLAND_NETWORK))
        }
    }

    @Test
    fun k68NewSourcesAreProxyEvidenceOnly() {
        assertEquals(
            "本机代理（remote=127.0.0.1）",
            K68TargetProgressMatrix.byTargetId("yiyin")?.networkEvidence,
        )
        assertEquals(
            "本机代理（remote=127.0.0.1）",
            K68TargetProgressMatrix.byTargetId("xinghai")?.networkEvidence,
        )
    }
}
