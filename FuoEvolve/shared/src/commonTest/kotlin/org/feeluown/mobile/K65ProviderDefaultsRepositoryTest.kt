package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.5：新安装默认启用、老用户 v2 迁移与用户关闭意图的仓库级测试。
 *
 * 守两条产品要求：
 * 1. 首次安装无需导入脚本即可搜索到已验收的独立替代来源；
 * 2. 老用户只迁移一次，用户明确关闭的来源升级后永远保持关闭。
 */
class K65ProviderDefaultsRepositoryTest {

    private val v0Defaults = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS
    private val v1Defaults = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1

    @Test
    fun freshInstallEnablesVerifiedK65ProvidersOutOfTheBox() = runTest {
        val store = MemorySettingsSnapshotStore()
        val repository = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)

        val settings = repository.awaitSettings()

        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, settings.enabledProviderIds)
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in settings.enabledProviderIds)
        assertTrue("nianxin-preview" !in settings.enabledProviderIds, "试听源不随首次安装默认启用")
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, settings.providerPresetMigrationVersion)
        assertFalse(settings.providerSelectionUserControlled, "首次安装尚未由用户显式控制")
        assertTrue(settings.userDisabledProviderIds.isEmpty())
        assertEquals(1, store.writes, "首次安装应写入带最新迁移版本的默认快照")
    }

    @Test
    fun v0UserUpgradeAddsV1AndV2DefaultsOnce() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v0Defaults,
                    providerDefaultsMigrationVersion = 0,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val repository = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
        val upgraded = repository.awaitSettings()

        assertEquals(
            v0Defaults + PROVIDER_DEFAULTS_ADDED_IN_V1 + PROVIDER_DEFAULTS_ADDED_IN_V2 +
                PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 +
                PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            upgraded.enabledProviderIds,
        )
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, upgraded.providerDefaultsMigrationVersion)
        assertFalse(upgraded.providerSelectionUserControlled)

        // 用户升级后主动关闭一个 v2 新增来源，重启后不得被迁移重新打开。
        repository.update { current ->
            current.copy(
                enabledProviderIds = current.enabledProviderIds - "changqing-independent",
                providerSelectionUserControlled = true,
                userDisabledProviderIds = current.userDisabledProviderIds + "changqing-independent",
            )
        }
        val reopened = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
        val afterRestart = reopened.awaitSettings()
        assertFalse("changqing-independent" in afterRestart.enabledProviderIds, "用户关闭后不得被迁移补回")
        assertTrue("changqing-independent" in afterRestart.userDisabledProviderIds)
        assertTrue("jamendo" in afterRestart.enabledProviderIds, "其它默认源不受影响")
    }

    @Test
    fun v1UserUpgradeOnlyAddsV2Defaults() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v1Defaults,
                    providerDefaultsMigrationVersion = 1,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertEquals(
            v1Defaults + PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 +
                PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            settings.enabledProviderIds,
        )
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun v1UserDisabledSourceIsNotReEnabledWhileOtherV2DefaultsAreAdded() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v1Defaults,
                    userDisabledProviderIds = setOf("stellarwave-independent"),
                    providerDefaultsMigrationVersion = 1,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertFalse("stellarwave-independent" in settings.enabledProviderIds, "用户明确关闭的来源不得被 v2 迁移补回")
        assertEquals(setOf("stellarwave-independent"), settings.userDisabledProviderIds)
        assertTrue("changqing-independent" in settings.enabledProviderIds)
        assertTrue("yuanli-independent" in settings.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun allDisabledUserStaysAllDisabledAcrossUpgrade() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = emptySet(),
                    providerSelectionUserControlled = true,
                    userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
                    providerDefaultsMigrationVersion = 1,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertTrue(settings.enabledProviderIds.isEmpty(), "用户关闭全部来源后升级必须保持全部关闭")
        assertTrue(settings.providerSelectionUserControlled)
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, settings.userDisabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun customSelectionNeverGetsK65Defaults() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = setOf("netease", "qqmusic"),
                    providerDefaultsMigrationVersion = 1,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertEquals(setOf("netease", "qqmusic"), settings.enabledProviderIds)
        assertTrue(settings.providerSelectionUserControlled)
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V2 })
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V3 })
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V4 })
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun legacyLoaderUserGetsK65DefaultsOnUpgrade() = runTest {
        val store = MemorySettingsSnapshotStore()
        val legacy = AppSettings(
            enabledProviderIds = v1Defaults,
            providerSelectionUserControlled = false,
            providerDefaultsMigrationVersion = 0,
            providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
        )
        val settings = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader { legacy },
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(
            v1Defaults + PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 +
                PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            settings.enabledProviderIds,
        )
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun explicitAllDisabledNeverFallsBackToDefaultsInPlaybackOrDownloadPaths() {
        val allDisabled = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(allDisabled.effectiveEnabledProviderIds().isEmpty())
        assertTrue(allDisabled.toPlaybackFeatureSettings().enabledProviderIds.isEmpty())
        assertTrue(allDisabled.effectiveReplacementProviderIds().isEmpty())

        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, AppSettings().effectiveEnabledProviderIds())
        assertEquals(
            DEFAULT_ENABLED_PROVIDER_IDS,
            AppSettings(enabledProviderIds = emptySet()).effectiveEnabledProviderIds(),
            "未显式控制的空集合仍按默认集归一化",
        )
    }

    private class MemorySettingsSnapshotStore(
        initial: SettingsSnapshotReadResult = SettingsSnapshotReadResult.Missing,
    ) : SettingsSnapshotStore {
        private var current: SettingsSnapshotReadResult = initial
        var writes: Int = 0
            private set

        override suspend fun read(): SettingsSnapshotReadResult = current

        override suspend fun write(snapshot: PersistedSettingsV1) {
            writes += 1
            current = SettingsSnapshotReadResult.Loaded(snapshot)
        }
    }
}
