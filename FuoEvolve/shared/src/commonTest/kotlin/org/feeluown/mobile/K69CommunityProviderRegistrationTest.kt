package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.sourceupdate.AdmissionStatus
import org.feeluown.mobile.sourceupdate.CommunityAdmissionLedger
import org.feeluown.mobile.sourceupdate.DefaultEligibilityEvaluator
import org.feeluown.mobile.sourceupdate.K67TargetStage
import org.feeluown.mobile.sourceupdate.K67Verification
import org.feeluown.mobile.sourceupdate.K68TargetProgressMatrix
import org.feeluown.mobile.sourceupdate.K69TargetProgressMatrix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** K6.9：新增两个 Provider 的生产注册、默认 v6、13 目标矩阵与安全边界。 */
class K69CommunityProviderRegistrationTest {

    private val v6Ids = linkedSetOf("suyin-audiomusic", "music-downloader-v6-legal")

    @Test
    fun allK69ProvidersAreRegisteredInProductionComposition() {
        val ids = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        v6Ids.forEach { id -> assertTrue(id in ids, "K6.9 声明的 Provider $id 必须注册") }
        assertEquals(v6Ids, PROVIDER_DEFAULTS_ADDED_IN_V6)
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION)
    }

    @Test
    fun onlyVerifiedK69ProvidersAreDefaultEnabledAndOrderedAfterEarlierOnes() {
        v6Ids.forEach { id ->
            assertTrue(id !in DEFAULT_ENABLED_PROVIDER_IDS, "K6.24 收敛后历史 CC 源移出新装默认启用集")
            assertTrue(id in DEFAULT_PROVIDER_ORDER_IDS, "保留默认顺序，便于用户显式开启")
        }
        assertEquals(4, DEFAULT_ENABLED_PROVIDER_IDS.size, "K6.24 收敛为 4 个中文有效来源")
        assertEquals(24, DEFAULT_PROVIDER_ORDER_IDS.size)
        val order = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val earlierMax = (DEFAULT_ENABLED_PROVIDER_IDS - v6Ids).maxOf { order.getValue(it) }
        assertTrue(earlierMax < v6Ids.minOf { order.getValue(it) })
    }

    @Test
    fun k69FactoriesCreateDistinctProviders() {
        val factories = ProviderComposition.createProviderFactories(
            http = ProviderHttpClient(),
            credentials = InMemoryProviderCredentialStore(),
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val names = v6Ids.associateWith { id ->
            val factory = factories[id]
            assertNotNull(factory, "缺少工厂：$id")
            val provider = factory()
            assertEquals(id, provider.id)
            provider.name
        }
        assertEquals(2, names.values.toSet().size)
        assertTrue(names.getValue("suyin-audiomusic").contains("溯音替代"))
        assertTrue(names.getValue("music-downloader-v6-legal").contains("音乐下载器 V6"))
    }

    @Test
    fun k69MatrixKeepsAllTargetsCompletesTwoAndLeavesMolanBlocked() {
        val m = K69TargetProgressMatrix
        assertEquals(13, m.TARGET_COUNT)
        assertEquals(13, m.records.size)
        assertEquals(12, m.implementedTargetCount())
        assertEquals(listOf("molan"), m.incompleteRecords().map { it.targetId })
        assertEquals(0, m.registeredNotDefaultRecords().size)
        assertEquals(v6Ids, m.defaultEnabledProviderIds() - K68TargetProgressMatrix.defaultEnabledProviderIds())
        assertEquals(K67TargetStage.DEFAULT_ENABLED, m.byTargetId("suyin")?.stage)
        assertEquals(K67TargetStage.DEFAULT_ENABLED, m.byTargetId("music-downloader-v6")?.stage)
        assertEquals(K67TargetStage.NOT_IMPLEMENTED, m.byTargetId("molan")?.stage)
        assertTrue(m.byTargetId("molan")!!.blockers.isNotEmpty())
        val compositionIds = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        assertTrue(compositionIds.containsAll(m.registeredProviderIds()))
        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("molan"))
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
        assertTrue(DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty())
    }

    @Test
    fun k69EvidenceNeverClaimsDeviceOrMainlandNetwork() {
        K69TargetProgressMatrix.records.forEach { record ->
            assertFalse(record.verification.contains(K67Verification.ANDROID_PLAYER))
            assertFalse(record.verification.contains(K67Verification.MAINLAND_NETWORK))
        }
        assertEquals(
            "本机代理（remote=127.0.0.1）",
            K69TargetProgressMatrix.byTargetId("suyin")?.networkEvidence,
        )
        assertEquals(
            "本机代理（remote=127.0.0.1）",
            K69TargetProgressMatrix.byTargetId("music-downloader-v6")?.networkEvidence,
        )
    }
}
