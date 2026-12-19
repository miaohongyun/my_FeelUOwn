package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 音源默认集一次性迁移测试（纯函数）。
 *
 * K6.7 起迁移分为四段：
 * - v0 → v4：补入 v1（jamendo）、v2、v3 与 v4（K6.7 新增四个通过桌面验收的来源）；
 * - v1 → v4：补入 v2、v3 与 v4；
 * - v2 → v4：补入 v3 与 v4；
 * - v3 → v4：只补入 v4；
 * - v4 及更高版本：不再补入，用户可自由关闭。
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
            old + PROVIDER_DEFAULTS_ADDED_IN_V1 + PROVIDER_DEFAULTS_ADDED_IN_V2 +
                PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 +
                PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            migrated.enabledProviderIds,
        )
    }

    @Test
    fun v1UserOnlyGetsV2V3AndV4Defaults() {
        // v1 用户已有 jamendo，不应重复计算，只补后续版本新增源。
        val v1Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo")
        val migrated = migrateProviderDefaults(v1Set, fromVersion = 1)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(
            v1Set + PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 +
                PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            migrated.enabledProviderIds,
        )
    }

    @Test
    fun v2UserOnlyGetsV3AndV4Defaults() {
        // v2 用户已有 K6.5 三个来源，升级后补入 K6.6 与 K6.7 新增来源。
        val v2Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2
        val migrated = migrateProviderDefaults(v2Set, fromVersion = 2)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(
            v2Set + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 +
                PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            migrated.enabledProviderIds,
        )
    }

    @Test
    fun v3UserOnlyGetsV4Defaults() {
        val v3Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3
        val migrated = migrateProviderDefaults(v3Set, fromVersion = 3)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(
            v3Set + PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            migrated.enabledProviderIds,
        )
    }

    @Test
    fun userDisabledV4SourceIsNeverReAddedByMigration() {
        val disabled = setOf("yuningxi-incompetech")
        val v3Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3
        val migrated = migrateProviderDefaults(
            enabledProviderIds = v3Set,
            fromVersion = 3,
            userControlled = false,
            userDisabledProviderIds = disabled,
        )
        assertFalse("yuningxi-incompetech" in migrated.enabledProviderIds, "用户明确关闭的来源不得被 v4 迁移补回")
        assertEquals(disabled, migrated.userDisabledProviderIds)
        assertTrue("fish-music-openmusicarchive" in migrated.enabledProviderIds)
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
        assertFalse(migrated.enabledProviderIds.any { it in PROVIDER_DEFAULTS_ADDED_IN_V4 })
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

    @Test
    fun v4UserOnlyGetsV5Defaults() {
        // K6.8：v4 用户升级到 v5 只补入中文流行与 78rpm 历史录音两个新默认源。
        val v4Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4
        val migrated = migrateProviderDefaults(v4Set, fromVersion = 4)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(v4Set + PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6, migrated.enabledProviderIds)
        assertEquals(setOf("yiyin-chinesepop", "xinghai-historical"), PROVIDER_DEFAULTS_ADDED_IN_V5)
    }

    @Test
    fun v5UserOnlyGetsV6Defaults() {
        val v5Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 +
            PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5
        val migrated = migrateProviderDefaults(v5Set, fromVersion = 5)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
        assertEquals(v5Set + PROVIDER_DEFAULTS_ADDED_IN_V6, migrated.enabledProviderIds)
        assertEquals(setOf("suyin-audiomusic", "music-downloader-v6-legal"), PROVIDER_DEFAULTS_ADDED_IN_V6)
    }

    @Test
    fun userDisabledV6SourceIsNeverReAddedByMigration() {
        val disabled = setOf("music-downloader-v6-legal")
        val v5Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 +
            PROVIDER_DEFAULTS_ADDED_IN_V4 + PROVIDER_DEFAULTS_ADDED_IN_V5
        val migrated = migrateProviderDefaults(
            enabledProviderIds = v5Set,
            fromVersion = 5,
            userDisabledProviderIds = disabled,
        )
        assertFalse("music-downloader-v6-legal" in migrated.enabledProviderIds)
        assertTrue("suyin-audiomusic" in migrated.enabledProviderIds)
        assertEquals(disabled, migrated.userDisabledProviderIds)
    }

    @Test
    fun k610V6UserKeepsPreviouslyEnabledZeroPlayableSources() {
        // K6.10 只调整新安装默认集；v6 老用户已启用的忆音/星海不被自动关闭。
        val v6Set = setOf("netease", "qqmusic", "yiyin-chinesepop", "xinghai-historical")
        val migrated = migrateProviderDefaults(v6Set, fromVersion = 6)
        assertEquals(v6Set, migrated.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
    }

    @Test
    fun k610AllDisabledAndCustomUsersAreNeverReEnabledByMigration() {
        val allDisabled = migrateProviderDefaults(
            enabledProviderIds = emptySet(),
            fromVersion = 0,
            userControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(allDisabled.enabledProviderIds.isEmpty())

        val custom = setOf("netease", "yiyin-chinesepop")
        val customMigrated = migrateProviderDefaults(custom, fromVersion = 0, userControlled = true)
        assertEquals(custom, customMigrated.enabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, customMigrated.migrationVersion)
    }

    @Test
    fun userDisabledV5SourceIsNeverReAddedByMigration() {
        // 用户在 v4 明确关闭的源，v5 迁移不得重新启用。
        val disabled = setOf("yiyin-chinesepop")
        val v4Set = setOf("netease", "qqmusic", "bilibili", "modeb", "jamendo") +
            PROVIDER_DEFAULTS_ADDED_IN_V2 + PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4
        val migrated = migrateProviderDefaults(
            enabledProviderIds = v4Set,
            fromVersion = 4,
            userControlled = false,
            userDisabledProviderIds = disabled,
        )
        assertFalse("yiyin-chinesepop" in migrated.enabledProviderIds, "用户关闭的 v5 源不得被补回")
        assertTrue("xinghai-historical" in migrated.enabledProviderIds, "其它 v5 源仍应补入")
        assertEquals(disabled, migrated.userDisabledProviderIds)
    }
}
