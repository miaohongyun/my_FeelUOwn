package org.feeluown.mobile

import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.sourceupdate.AdmissionStatus
import org.feeluown.mobile.sourceupdate.CommunityAdmissionLedger
import org.feeluown.mobile.sourceupdate.DefaultEligibilityEvaluator
import org.feeluown.mobile.sourceupdate.K610TargetProgressMatrix
import org.feeluown.mobile.sourceupdate.K67TargetStage
import org.feeluown.mobile.sourceupdate.K67Verification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.10：13 目标阶段矩阵、零可播放来源降权与默认配置边界。
 *
 * 守住：13 目标不删不改；忆音/星海标 PARTIAL 且不再默认启用；v6 迁移基线不变；
 * 用户显式关闭、全关、自定义集合不受影响；不伪造设备或大陆网络证据。
 */
class K610CommunityProviderRegistrationTest {

    private val zeroPlayableIds = linkedSetOf("yiyin-chinesepop", "xinghai-historical")

    @Test
    fun allThirteenTargetsAreKeptWithHonestStages() {
        val m = K610TargetProgressMatrix
        assertEquals(13, m.TARGET_COUNT)
        assertEquals(13, m.records.size)
        assertEquals(
            setOf(
                "changqing", "stellarwave", "yuanli-decompiled", "nianxin", "qdy",
                "yuningxi", "molan", "xinghai", "suyin", "music-downloader-v6",
                "yiyin", "tongyi", "fish-music",
            ),
            m.records.map { it.targetId }.toSet(),
        )
        assertEquals(10, m.implementedTargetCount())
        assertEquals(2, m.partialRecords().size)
        assertEquals(setOf("yiyin", "xinghai"), m.partialRecords().map { it.targetId }.toSet())
        assertEquals(listOf("molan"), m.incompleteRecords().map { it.targetId })
        assertEquals(3, m.pendingRecords().size)
        assertEquals(0, m.registeredNotDefaultRecords().size)
    }

    @Test
    fun k610DefaultEnabledProvidersMatchFreshInstallSet() {
        val m = K610TargetProgressMatrix
        // 矩阵只登记 13 个目标的替代 Provider，不含 netease/qqmusic/bilibili/modeb/jamendo 五个基础源。
        // K6.24 收敛后历史 CC 默认源移出新装默认启用集，保留默认顺序；矩阵为历史快照不改写。
        assertEquals(
            setOf(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID),
            DEFAULT_ENABLED_PROVIDER_IDS - LEGACY_DEFAULT_ENABLED_PROVIDER_IDS - PROVIDER_DEFAULTS_ADDED_IN_V1,
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(m.defaultEnabledProviderIds()))
        assertEquals(4, DEFAULT_ENABLED_PROVIDER_IDS.size, "K6.24 收敛为 4 个中文有效来源")
        assertTrue(m.registeredProviderIds().containsAll(zeroPlayableIds))
        assertTrue(zeroPlayableIds.none { it in DEFAULT_ENABLED_PROVIDER_IDS })
        assertEquals(zeroPlayableIds, DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS)
        val compositionIds = ProviderComposition.providerInfos().map { it.providerId }.toSet()
        assertTrue(compositionIds.containsAll(m.registeredProviderIds()))
    }

    @Test
    fun partialTargetsKeepProvidersButNotPlaybackClaims() {
        K610TargetProgressMatrix.partialRecords().forEach { record ->
            assertEquals(K67TargetStage.PARTIAL, record.stage)
            assertTrue(record.providerIds.isNotEmpty(), "${record.targetId} 目标保留，Provider 不删除")
            assertTrue(record.defaultEnabledProviderIds.isEmpty())
            assertTrue(record.independentSources.isNotEmpty())
            assertTrue(record.blockers.isNotEmpty())
            assertTrue(record.nextStep.isNotBlank())
            assertTrue(record.coverageNote.contains("可播放 0"))
            assertTrue(K67Verification.MOCK_TESTS in record.verification)
            assertTrue(K67Verification.REAL_SEARCH in record.verification)
            assertFalse(K67Verification.REAL_AUDIO_RESPONSE in record.verification)
            assertFalse(K67Verification.REAL_DECODE in record.verification)
        }
    }

    @Test
    fun noRecordClaimsDeviceOrMainlandNetworkVerification() {
        K610TargetProgressMatrix.records.forEach { record ->
            assertFalse(K67Verification.ANDROID_PLAYER in record.verification)
            assertFalse(K67Verification.MAINLAND_NETWORK in record.verification)
        }
        assertEquals(
            "本机代理（remote=127.0.0.1）",
            K610TargetProgressMatrix.byTargetId("yiyin")?.networkEvidence,
        )
        assertEquals(
            "本机代理（remote=127.0.0.1）",
            K610TargetProgressMatrix.byTargetId("xinghai")?.networkEvidence,
        )
    }

    @Test
    fun v6MigrationBaselineIsPreservedAndHistoricalAdmissionIsNotRelaxed() {
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION)
        assertEquals(zeroPlayableIds, PROVIDER_DEFAULTS_ADDED_IN_V5)
        assertEquals(
            setOf("suyin-audiomusic", "music-downloader-v6-legal"),
            PROVIDER_DEFAULTS_ADDED_IN_V6,
        )
        assertEquals(AdmissionStatus.STATIC_BLOCKED, CommunityAdmissionLedger.statusOf("molan"))
        assertEquals(AdmissionStatus.STATIC_NEEDS_REVIEW, CommunityAdmissionLedger.statusOf("yiyin"))
        assertTrue(CommunityAdmissionLedger.defaultEligibleIds().isEmpty())
        assertTrue(DefaultEligibilityEvaluator.defaultExecutableIds().isEmpty())
    }

    @Test
    fun factoriesStillCreateDistinctRegisteredProviders() {
        val factories = ProviderComposition.createProviderFactories(
            http = ProviderHttpClient(),
            credentials = InMemoryProviderCredentialStore(),
            dynamic = DynamicProviderDependencies(jamendoClientId = { "test-client" }),
        )
        val names = zeroPlayableIds.associateWith { id ->
            val factory = factories[id]
            assertEquals(id, factory?.invoke()?.id)
            factory?.invoke()?.name
        }
        assertEquals(2, names.values.toSet().size)
    }
}
