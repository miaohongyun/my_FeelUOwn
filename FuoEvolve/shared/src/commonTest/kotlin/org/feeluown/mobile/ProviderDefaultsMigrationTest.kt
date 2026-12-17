package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 音源默认集一次性迁移测试（纯函数）。
 *
 * K6.6 起迁移分为三段：
 * - v0 → v3：补入 v1（jamendo）、v2（三个已验证独立替代 Provider）与 v3（K6.6 新增三个默认源）；
 * - v1 → v3：补入 v2 与 v3；
 * - v2 → v3：只补入 v3；
 * - v3 及更高版本：不再补入，用户可自由关闭。
 */
class ProviderDefaultsMigrationTest {

    @Test
    fun oldUserGetsNewlyDefaultedSourcesOnce() {
        // 老用户快照：v0、enabledProviderIds 为 v0 历史默认集。
        val old = setOf("netease", "qqmusic", "bilibili", "modeb")
        val migrated = migrateProviderDefaults(old, fromVersion = 0)
        assertTrue("jamendo" in migrated.enabledProviderIds, "升级后应自动补入 jamendo")
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(
            old + PROVIDER_DEFAULTS_ADDED_IN_V1 + PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3,
            migrated.enabledProviderIds,
        )
    }

    @Test
    fun v1UserOnlyGetsV2AndV3Defaults() {
        // v1 用户已有 jamendo，不应重复计算，只补 v2 与 v3 新增源。
        val v1Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo")
        val migrated = migrateProviderDefaults(v1Set, fromVersion = 1)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(v1Set + PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3, migrated.enabledProviderIds)
    }

    @Test
    fun v2UserOnlyGetsV3Defaults() {
        // v2 用户已有 K6.5 三个来源，升级到 v3 只补 K6.6 新增三个来源。
        val v2Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2
        val migrated = migrateProviderDefaults(v2Set, fromVersion = 2)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(v2Set + PROVIDER_DEFAULTS_ADDED_IN_V3, migrated.enabledProviderIds)
    }

    @Test
    fun userDisabledV3SourceIsNeverReAddedByMigration() {
        val disabled = setOf("changqing-fma")
        val migrated = migrateProviderDefaults(
            enabledProviderIds = setOf("netease", "qqmusic"),
            fromVersion = 2,
            userControlled = false,
            userDisabledProviderIds = disabled,
        )
        assertFalse("changqing-fma" in migrated.enabledProviderIds, "用户明确关闭的来源不得被 v3 迁移补回")
        assertEquals(disabled, migrated.userDisabledProviderIds)
        assertTrue(migrated.enabledProviderIds.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V3 - disabled))
    }

    @Test
    fun migrationIsIdempotentSoUserCanDisableAfterwards() {
        // 迁移跑过一次后（v2），即使用户主动关掉新默认源，也不再被补回。
        val userDisabled = setOf("netease", "qqmusic", "bilibili", "modeb")
        val again = migrateProviderDefaults(
            enabledProviderIds = userDisabled,
            fromVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        assertEquals(userDisabled, again.enabledProviderIds, "当前版本后不得再补入，用户可自由关闭")
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, again.migrationVersion)
    }

    @Test
    fun userDisabledV2SourceIsNeverReAddedByMigration() {
        val disabled = setOf("changqing-independent")
        val migrated = migrateProviderDefaults(
            enabledProviderIds = setOf("netease", "qqmusic"),
            fromVersion = 1,
            userControlled = false,
            userDisabledProviderIds = disabled,
        )
        assertFalse("changqing-independent" in migrated.enabledProviderIds, "用户明确关闭的来源不得被迁移补回")
        assertEquals(disabled, migrated.userDisabledProviderIds)
        assertTrue(migrated.enabledProviderIds.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V2 - disabled))
    }

    @Test
    fun explicitlyControlledUserIsNeverGivenV2Defaults() {
        // 用户自定义集合：只推进版本号，不补任何新默认源。
        val custom = setOf("netease", "qqmusic")
        val migrated = migrateProviderDefaults(
            enabledProviderIds = custom,
            fromVersion = 1,
            userControlled = true,
        )
        assertEquals(custom, migrated.enabledProviderIds)
        assertFalse(migrated.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V2 })
        assertFalse(migrated.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V3 })
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
    }

    @Test
    fun allDisabledUserStaysAllDisabledAcrossV2Migration() {
        val migrated = migrateProviderDefaults(
            enabledProviderIds = emptySet(),
            fromVersion = 0,
            userControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(migrated.enabledProviderIds.isEmpty(), "用户关闭全部来源后升级必须保持全部关闭")
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
    }

    @Test
    fun futureVersionIsLeftAlone() {
        val custom = setOf("netease", "jamendo")
        val result = migrateProviderDefaults(custom, fromVersion = 99)
        assertEquals(custom, result.enabledProviderIds, "高于当前版本的快照不应被改写")
        assertEquals(99, result.migrationVersion)
    }

    @Test
    fun freshInstallAlreadyAtCurrentVersionNeedsNoMigration() {
        val fresh = DEFAULT_ENABLED_PROVIDER_IDS
        val result = migrateProviderDefaults(fresh, fromVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION)
        assertEquals(fresh, result.enabledProviderIds)
    }
}
