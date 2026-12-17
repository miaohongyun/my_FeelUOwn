package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 音源默认集一次性迁移测试（纯函数）。
 *
 * K6.5 起迁移分为两段：
 * - v0 → v2：补入 v1（jamendo）与 v2（三个已验证独立替代 Provider）；
 * - v1 → v2：只补入 v2；
 * - v2 及更高版本：不再补入，用户可自由关闭。
 */
class ProviderDefaultsMigrationTest {

    @Test
    fun oldUserGetsNewlyDefaultedJamendoAndV2SourcesOnce() {
        // 老用户快照：v0、enabledProviderIds 为 v0 历史默认集。
        val old = setOf("netease", "qqmusic", "bilibili", "modeb")
        val migrated = migrateProviderDefaults(old, fromVersion = 0)
        assertTrue("jamendo" in migrated.enabledProviderIds, "升级后应自动补入 jamendo")
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(
            old + PROVIDER_DEFAULTS_ADDED_IN_V1 + PROVIDER_DEFAULTS_ADDED_IN_V2,
            migrated.enabledProviderIds,
        )
    }

    @Test
    fun v1UserOnlyGetsV2Defaults() {
        // v1 用户已有 jamendo，不应重复计算，只补 v2 新增源。
        val v1Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo")
        val migrated = migrateProviderDefaults(v1Set, fromVersion = 1)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(v1Set + PROVIDER_DEFAULTS_ADDED_IN_V2, migrated.enabledProviderIds)
    }

    @Test
    fun migrationIsIdempotentSoUserCanDisableAfterwards() {
        // 迁移跑过一次后（v2），即使用户主动关掉新默认源，也不再被补回。
        val userDisabled = setOf("netease", "qqmusic", "bilibili", "modeb")
        val again = migrateProviderDefaults(
            enabledProviderIds = userDisabled,
            fromVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        assertEquals(userDisabled, again.enabledProviderIds, "v2 后不得再补入，用户可自由关闭")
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
