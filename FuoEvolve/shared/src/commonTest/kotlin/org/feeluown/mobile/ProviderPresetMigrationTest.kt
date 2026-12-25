package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.24-B 一次性默认源收敛迁移测试。
 *
 * 守三条边界：
 * 1. 从未显式控制的用户收敛到新默认集（含主中文聚合源，不含 12 个 CC 目录源）；
 * 2. 显式控制用户只追加一次主聚合源，手动关闭后不再被强行加回；
 * 3. 用户显式全关空集保持空集，effectiveEnabledProviderIds 不回退默认集。
 */
class ProviderPresetMigrationTest {

    @Test
    fun freshPresetConvergesToChineseDefaultAndDropsCcCatalog() {
        val migrated = migrateProviderPreset(
            enabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
            fromVersion = 0,
            userControlled = false,
        )
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, migrated.enabledProviderIds)
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in migrated.enabledProviderIds)
        assertTrue(K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS.none { it in migrated.enabledProviderIds })
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, migrated.migrationVersion)
    }

    @Test
    fun controlledUserGetsMainAggregateOnceAndManualCloseStaysClosed() {
        val first = migrateProviderPreset(
            enabledProviderIds = setOf("netease"),
            fromVersion = 0,
            userControlled = true,
        )
        assertEquals(setOf("netease", PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID), first.enabledProviderIds)
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, first.migrationVersion)

        // 用户随后手动关闭主聚合源，保存并再次加载迁移；版本号已到位，不得再加回。
        val afterManualClose = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID),
            providerPresetMigrationVersion = first.migrationVersion,
        )
        val second = migrateProviderPreset(
            enabledProviderIds = afterManualClose.enabledProviderIds,
            fromVersion = afterManualClose.providerPresetMigrationVersion,
            userControlled = afterManualClose.providerSelectionUserControlled,
            userDisabledProviderIds = afterManualClose.userDisabledProviderIds,
        )
        assertEquals(setOf("netease"), second.enabledProviderIds)
        assertFalse(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID in second.enabledProviderIds)
    }

    @Test
    fun explicitAllOffStaysEmptyAndNeverFallsBackToDefault() {
        val migrated = migrateProviderPreset(
            enabledProviderIds = emptySet(),
            fromVersion = 0,
            userControlled = true,
        )
        assertEquals(emptySet(), migrated.enabledProviderIds)
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, migrated.migrationVersion)
        val settings = AppSettings(
            enabledProviderIds = migrated.enabledProviderIds,
            providerSelectionUserControlled = true,
        )
        assertEquals(emptySet(), settings.effectiveEnabledProviderIds())
    }

    @Test
    fun onceMigratedRerunIsIdempotent() {
        val migrated = migrateProviderPreset(
            enabledProviderIds = setOf("netease"),
            fromVersion = 0,
            userControlled = true,
        )
        val again = migrateProviderPreset(
            enabledProviderIds = migrated.enabledProviderIds,
            fromVersion = migrated.migrationVersion,
            userControlled = true,
        )
        assertEquals(migrated.enabledProviderIds, again.enabledProviderIds)
        assertEquals(migrated.migrationVersion, again.migrationVersion)
    }
}
