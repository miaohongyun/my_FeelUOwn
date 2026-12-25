package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.6：默认配置 v3 的仓库级迁移测试。
 *
 * 守的是产品要求：老用户升级只补一次 v3 新增来源；用户明确关闭的来源永远保持关闭；
 * 显式全关保持全关；自定义集合不因升级被改写。
 */
class K66ProviderDefaultsRepositoryTest {

    private val v0Defaults = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS
    private val v1Defaults = v0Defaults + PROVIDER_DEFAULTS_ADDED_IN_V1
    private val v2Defaults = v1Defaults + PROVIDER_DEFAULTS_ADDED_IN_V2

    @Test
    fun freshInstallEnablesAllK66DefaultsOutOfTheBox() = runTest {
        val store = MemorySettingsSnapshotStore()
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, settings.enabledProviderIds)
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in settings.enabledProviderIds)
        assertTrue("nianxin-preview" !in settings.enabledProviderIds)
        assertTrue("fish-music-openverse" !in settings.enabledProviderIds, "匿名检索空结果来源不默认启用")
        assertEquals(4, settings.enabledProviderIds.size, "K6.24 收敛为 4 个中文有效来源")
        assertEquals(6, settings.providerDefaultsMigrationVersion)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, settings.providerPresetMigrationVersion)
        assertFalse(settings.providerSelectionUserControlled)
        assertEquals(1, store.writes)
    }

    @Test
    fun v2UserUpgradeAddsOnlyV3Defaults() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v2Defaults,
                    providerDefaultsMigrationVersion = 2,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertEquals(v2Defaults + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6, settings.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
        assertFalse(settings.providerSelectionUserControlled)
        assertTrue(settings.enabledProviderIds.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V2), "不得丢失 K6.5 来源")
    }

    @Test
    fun v3UserUpgradeAddsOnlyV4Defaults() = runTest {
        val v3Defaults = v2Defaults + PROVIDER_DEFAULTS_ADDED_IN_V3
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v3Defaults,
                    providerDefaultsMigrationVersion = 3,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertEquals(v3Defaults + PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6, settings.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
        assertFalse(settings.providerSelectionUserControlled)
        assertTrue(settings.enabledProviderIds.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V3), "不得丢失 K6.6 来源")
    }

    @Test
    fun v3UserDisabledV4SourceIsNeverReEnabledWhileOthersAreAdded() = runTest {
        val v3Defaults = v2Defaults + PROVIDER_DEFAULTS_ADDED_IN_V3
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v3Defaults,
                    userDisabledProviderIds = setOf("yuningxi-incompetech"),
                    providerDefaultsMigrationVersion = 3,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertFalse("yuningxi-incompetech" in settings.enabledProviderIds, "用户明确关闭的来源不得被 v4 迁移补回")
        assertEquals(setOf("yuningxi-incompetech"), settings.userDisabledProviderIds)
        assertTrue("fish-music-openmusicarchive" in settings.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun v2UserDisabledV3SourceIsNeverReEnabledWhileOthersAreAdded() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v2Defaults,
                    userDisabledProviderIds = setOf("qdy-opengameart"),
                    providerDefaultsMigrationVersion = 2,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertFalse("qdy-opengameart" in settings.enabledProviderIds, "用户明确关闭的来源不得被 v3 迁移补回")
        assertEquals(setOf("qdy-opengameart"), settings.userDisabledProviderIds)
        assertTrue("changqing-fma" in settings.enabledProviderIds)
        assertTrue("nianxin-scottbuckley" in settings.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun v2UserDisabledV2SourceStaysDisabledAfterV3Upgrade() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = v2Defaults - "stellarwave-independent",
                    userDisabledProviderIds = setOf("stellarwave-independent"),
                    providerSelectionUserControlled = false,
                    providerDefaultsMigrationVersion = 2,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertFalse("stellarwave-independent" in settings.enabledProviderIds)
        assertTrue("stellarwave-independent" in settings.userDisabledProviderIds)
        assertTrue(settings.enabledProviderIds.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V3))
    }

    @Test
    fun allDisabledUserStaysAllDisabledAcrossV3Upgrade() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = emptySet(),
                    providerSelectionUserControlled = true,
                    userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
                    providerDefaultsMigrationVersion = 2,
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
        assertTrue(settings.effectiveEnabledProviderIds().isEmpty())
        assertTrue(settings.toPlaybackFeatureSettings().enabledProviderIds.isEmpty())
        assertTrue(settings.effectiveReplacementProviderIds().isEmpty())
    }

    @Test
    fun customV2SelectionNeverGetsV3Defaults() = runTest {
        val store = MemorySettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = setOf("netease", "qqmusic"),
                    providerDefaultsMigrationVersion = 2,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
            .awaitSettings()

        assertEquals(setOf("netease", "qqmusic"), settings.enabledProviderIds)
        assertTrue(settings.providerSelectionUserControlled)
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V3 })
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V4 })
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun legacyLoaderUserWithV2DefaultsGetsV3DefaultsOnUpgrade() = runTest {
        val store = MemorySettingsSnapshotStore()
        val legacy = AppSettings(
            enabledProviderIds = v2Defaults,
            providerSelectionUserControlled = false,
            providerDefaultsMigrationVersion = 2,
            providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
        )
        val settings = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader { legacy },
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(v2Defaults + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6, settings.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
    }

    @Test
    fun legacyLoaderUserWithCustomSelectionIsNotExpanded() = runTest {
        val store = MemorySettingsSnapshotStore()
        val legacy = AppSettings(
            enabledProviderIds = setOf("netease", "jamendo"),
            providerSelectionUserControlled = true,
            providerDefaultsMigrationVersion = 2,
            providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION, // 隔离 K6.24 收敛
        )
        val settings = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader { legacy },
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(setOf("netease", "jamendo"), settings.enabledProviderIds)
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V3 })
        assertFalse(settings.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V4 })
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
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
