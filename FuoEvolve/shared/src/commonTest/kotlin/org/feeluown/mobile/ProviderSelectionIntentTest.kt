package org.feeluown.mobile

import kotlinx.coroutines.test.runTest
import org.feeluown.mobile.feature.providercatalog.ProviderCatalogPreferences
import org.feeluown.mobile.feature.providercatalog.applyProviderToggle
import org.feeluown.mobile.feature.providercatalog.normalizedEnabledProviderIds
import org.feeluown.mobile.feature.providercatalog.updatedEnabledProviderIds
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.source.shouldAutoEnableLxScript
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.2.2 用户启用意图持久化测试。
 *
 * 守的是同一句话：**用户关掉的东西，重启、装脚本、刷目录都不能偷偷打开。**
 *
 * 「重启」在测试里用「写盘再读回」模拟：`toPersistedSettings()` → `toAppSettings()`，
 * 因为问题恰恰出在这条链路上（集合为空被当成「没配置过」）。
 */
class ProviderSelectionIntentTest {

    private val available = listOf(
        "stellarwave-aggregate", "quandouya-aggregate", "publicweb-aggregate",
        "netease", "qqmusic", "bilibili", "modeb", "jamendo", "lxscript",
        "changqing-independent", "stellarwave-independent", "yuanli-independent",
        "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
        "changqing-internetarchive", "tongyi-wikimedia",
        "yuningxi-incompetech", "fish-music-openmusicarchive",
        "yiyin-chinesepop", "xinghai-historical",
        "suyin-audiomusic", "music-downloader-v6-legal",
    )

    private fun restart(settings: AppSettings): AppSettings =
        settings.toPersistedSettings().toAppSettings()

    @Test
    fun freshInstallInitializesDefaultSetOnce() {
        // 从未配置过：允许用默认集初始化。
        val first = normalizedEnabledProviderIds(
            configuredProviderIds = emptySet(),
            availableProviderIds = available,
            defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
            userControlled = false,
        )
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, first, "首次安装应启用默认集")

        // 初始化后再算一遍结果不变（幂等，不会每次启动都重算成别的）。
        val second = normalizedEnabledProviderIds(
            configuredProviderIds = first,
            availableProviderIds = available,
            defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
            userControlled = false,
        )
        assertEquals(first, second, "默认集初始化必须幂等")
    }

    @Test
    fun disabledProviderStaysDisabledAfterRestart() {
        val before = AppSettings(
            enabledProviderIds = setOf("netease", "qqmusic"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("jamendo", "bilibili"),
        )
        val after = restart(before)

        assertEquals(setOf("netease", "qqmusic"), after.enabledProviderIds, "关闭的音源重启后仍应关闭")
        assertEquals(setOf("jamendo", "bilibili"), after.userDisabledProviderIds, "明确关闭名单必须保留")
        assertTrue(after.providerSelectionUserControlled, "用户控制标记必须保留")
        assertEquals(
            setOf("netease", "qqmusic"),
            normalizedEnabledProviderIds(
                configuredProviderIds = after.enabledProviderIds,
                availableProviderIds = available,
                defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
                userControlled = after.providerSelectionUserControlled,
            ),
            "重启后的归一化不得把关闭的音源加回来",
        )
    }

    @Test
    fun emptySelectionRoundTripsThroughPersistence() {
        val before = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
        )
        val persisted = before.toPersistedSettings()
        assertEquals(emptySet<String>(), persisted.enabledProviderIds, "空集合必须原样写盘")
        assertEquals(true, persisted.providerSelectionUserControlled, "用户控制标记必须写盘")

        val after = restart(before)
        assertEquals(emptySet<String>(), after.enabledProviderIds, "空集合读回后仍是空集")
        assertTrue(after.providerSelectionUserControlled, "空集合必须被认作「用户显式选择」")
    }

    @Test
    fun emptySelectionIsNotRestoredToDefaults() {
        val after = restart(
            AppSettings(enabledProviderIds = emptySet(), providerSelectionUserControlled = true),
        )
        assertEquals(
            emptySet<String>(),
            normalizedEnabledProviderIds(
                configuredProviderIds = after.enabledProviderIds,
                availableProviderIds = available,
                defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
                userControlled = after.providerSelectionUserControlled,
            ),
            "用户关掉全部音源后，归一化不得回退默认集",
        )
    }

    @Test
    fun legacyNonEmptySelectionIsPreserved() {
        // 老快照：没有新字段，enabledProviderIds 非空。
        val legacy = PersistedSettingsV1(
            enabledProviderIds = setOf("netease"),
            providerDefaultsMigrationVersion = 1,
        )
        val settings = legacy.toAppSettings()
        assertEquals(setOf("netease"), settings.enabledProviderIds, "老版本的用户选择不能被覆盖")
        assertFalse(settings.providerSelectionUserControlled, "非空老快照无法判断意图，按未知处理")

        // 一次性迁移按分段规则补新增默认源（v0 补 v1..v6），不会把用户选择丢掉。
        val migrated = migrateProviderDefaults(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = 0,
            userControlled = settings.providerSelectionUserControlled,
        )
        assertEquals(
            setOf("netease") + PROVIDER_DEFAULTS_ADDED_IN_V1 + PROVIDER_DEFAULTS_ADDED_IN_V2 +
                PROVIDER_DEFAULTS_ADDED_IN_V3 + PROVIDER_DEFAULTS_ADDED_IN_V4 +
                PROVIDER_DEFAULTS_ADDED_IN_V5 + PROVIDER_DEFAULTS_ADDED_IN_V6,
            migrated.enabledProviderIds,
            "迁移后必须仍保留用户选择",
        )
    }

    @Test
    fun legacyExplicitEmptySelectionIsNotRestored() {
        // 老快照：没有新字段，但集合是空的 —— 只可能是用户自己关光的（默认集永远非空）。
        val legacy = PersistedSettingsV1(
            enabledProviderIds = emptySet(),
            providerDefaultsMigrationVersion = 0,
        )
        val settings = legacy.toAppSettings()
        assertTrue(settings.providerSelectionUserControlled, "老快照的空集合必须被认作显式选择")
        assertEquals(emptySet<String>(), settings.enabledProviderIds)

        val migrated = migrateProviderDefaults(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = 0,
            userControlled = settings.providerSelectionUserControlled,
        )
        assertEquals(emptySet<String>(), migrated.enabledProviderIds, "迁移不得恢复默认集")
        assertEquals(
            CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
            migrated.migrationVersion,
            "版本号仍要推进，避免每次启动重试",
        )
    }

    @Test
    fun legacyMissingEnabledKeyUsesDefaults() {
        // 连键都没有（全新安装 / 被系统清过）：允许初始化默认集。
        val legacy = PersistedSettingsV1()
        val settings = legacy.toAppSettings()
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, settings.enabledProviderIds, "缺键应按默认集初始化")
        assertFalse(settings.providerSelectionUserControlled, "缺键不算用户显式控制")
    }

    @Test
    fun userControlledFlagRoundTripsUnchanged() {
        val before = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
        )
        val after = restart(before)
        assertTrue(after.providerSelectionUserControlled, "标记必须原样读回")
        assertEquals(setOf("qqmusic"), after.userDisabledProviderIds)
        assertEquals(setOf("netease"), after.enabledProviderIds)
    }

    @Test
    fun lxscriptInstallNeverReenablesUserDisabledSource() {
        // 用户显式关掉过 lxscript：装脚本不能把它打开。
        assertFalse(
            shouldAutoEnableLxScript(
                AppSettings(
                    enabledProviderIds = setOf("netease"),
                    providerSelectionUserControlled = true,
                    userDisabledProviderIds = setOf("lxscript"),
                ),
            ),
            "用户关掉的 lxscript 不得被脚本安装重新启用",
        )

        // 已经启用：不需要重复启用。
        assertFalse(
            shouldAutoEnableLxScript(AppSettings(enabledProviderIds = setOf("lxscript"))),
            "已启用时不应重复触发",
        )

        // 从没碰过这个开关：允许自动打开（原有行为）。
        assertTrue(
            shouldAutoEnableLxScript(AppSettings(enabledProviderIds = setOf("netease"))),
            "用户从未关闭 lxscript 时应保持自动启用行为",
        )
    }

    @Test
    fun togglingProviderRecordsUserIntentAndDenyList() = runTest {
        val initial = ProviderCatalogPreferences(
            enabledProviderIds = setOf("netease", "qqmusic"),
        )
        val disabled = applyProviderToggle(
            settings = initial,
            providerId = "qqmusic",
            enabled = false,
            availableProviderIds = available,
            defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertEquals(setOf("netease"), disabled.enabledProviderIds)
        assertTrue(disabled.providerSelectionUserControlled, "用户点了开关就必须标记为显式控制")
        assertEquals(setOf("qqmusic"), disabled.userDisabledProviderIds, "关掉的必须进「明确不要」名单")

        // 再打开：从名单里移除。
        val reEnabled = applyProviderToggle(
            settings = disabled,
            providerId = "qqmusic",
            enabled = true,
            availableProviderIds = available,
            defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertEquals(setOf("netease", "qqmusic"), reEnabled.enabledProviderIds)
        assertTrue(reEnabled.userDisabledProviderIds.isEmpty(), "重新打开后应移出名单")
    }

    @Test
    fun lastProviderCanBeDisabled() {
        // K6.2.2：允许关掉最后一个音源。以前静默拒绝，用户以为关了，重启又"恢复"。
        assertEquals(
            emptySet<String>(),
            updatedEnabledProviderIds(
                current = setOf("netease"),
                providerId = "netease",
                enabled = false,
                availableProviderIds = listOf("netease", "qqmusic"),
                defaultEnabledProviderIds = setOf("netease"),
                userControlled = true,
            ),
            "关闭最后一个音源必须成功，结果是空集",
        )
    }

    @Test
    fun repositoryHonorsEmptyEnabledSet() = runTest {
        val repository = KotlinProviderRepository(
            http = ProviderHttpClient(),
            credentials = InMemoryProviderCredentialStore(),
        )
        repository.updateEnabledProviders(emptySet())
        assertTrue(
            repository.enabledProviderIdsSnapshot().isEmpty(),
            "Repository 收到空集合后，实际启用集合必须为空（不得回退默认集）",
        )

        repository.updateEnabledProviders(setOf("not-a-real-provider"))
        assertTrue(
            repository.enabledProviderIdsSnapshot().isEmpty(),
            "未知 id 不能变成默认集，只能被过滤掉",
        )
    }

    @Test
    fun androidLegacyKeyPresenceDistinguishesEmptyFromUnset() {
        // 老 SharedPreferences：键不存在 = 从未设置；键存在但为空 = 用户关光了。
        val unset = legacyProviderSelectionFrom(null)
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, unset.enabledProviderIds, "缺键应走默认集")
        assertFalse(unset.userControlled, "缺键不算显式控制")

        val explicitEmpty = legacyProviderSelectionFrom(emptySet())
        assertTrue(explicitEmpty.enabledProviderIds.isEmpty(), "空集必须原样保留")
        assertTrue(explicitEmpty.userControlled, "键存在且为空 = 用户显式关光")
        assertEquals(
            LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
            explicitEmpty.userDisabledProviderIds,
            "只把历史默认集记为「用户明确不要」，不把 v1 才加入默认的 jamendo 算进去",
        )
        assertFalse(
            "jamendo" in explicitEmpty.userDisabledProviderIds,
            "K6.2.3：不能把尚未成为旧默认源的 jamendo 推断为用户主动禁用",
        )

        val partial = legacyProviderSelectionFrom(setOf("netease", "qqmusic"))
        assertEquals(setOf("netease", "qqmusic"), partial.enabledProviderIds, "用户选择不能丢")
        assertTrue(partial.userControlled, "非历史默认的非空集合视为用户自定义")
        assertEquals(
            LEGACY_DEFAULT_ENABLED_PROVIDER_IDS - setOf("netease", "qqmusic"),
            partial.userDisabledProviderIds,
            "只把历史默认集里缺的记为明确关闭，不推断 jamendo 等后来加入的来源",
        )
    }

    @Test
    fun legacyDefaultSetIsNotTreatedAsExplicitUserControl() {
        // K6.2.3：键存在且恰好等于任一历史默认集 —— 无法证明用户手动改过（旧版本可能顺手写默认集）。
        LEGACY_DEFAULT_ENABLED_PROVIDER_SETS.forEach { historicalDefault ->
            val legacyDefault = legacyProviderSelectionFrom(historicalDefault)
            assertEquals(historicalDefault, legacyDefault.enabledProviderIds)
            assertFalse(
                legacyDefault.userControlled,
                "与历史默认集相同不认定为用户显式操作：$historicalDefault",
            )
            assertTrue(legacyDefault.userDisabledProviderIds.isEmpty(), "不得凭空推断用户禁用")

            // 走一次性迁移：补入 jamendo，且禁用名单保持为空（不产生 enabled/disabled 冲突）。
            val migrated = migrateProviderDefaults(
                enabledProviderIds = legacyDefault.enabledProviderIds,
                fromVersion = 0,
                userControlled = legacyDefault.userControlled,
                userDisabledProviderIds = legacyDefault.userDisabledProviderIds,
            )
            assertTrue("jamendo" in migrated.enabledProviderIds, "历史默认集用户应获得 jamendo")
            assertTrue(migrated.userDisabledProviderIds.isEmpty(), "迁移不得把 jamendo 推断成禁用")
            assertTrue(
                migrated.enabledProviderIds.intersect(migrated.userDisabledProviderIds).isEmpty(),
                "enabled 与 userDisabled 必须互斥",
            )
        }
    }

    @Test
    fun legacyHistoricalDefaultSnapshotsDoNotInferDisabledProviders() {
        // 老快照（DataStore 路径）与 Android 旧存储必须用同一套历史默认基线。
        LEGACY_DEFAULT_ENABLED_PROVIDER_SETS.forEach { historicalDefault ->
            val settings = PersistedSettingsV1(
                enabledProviderIds = historicalDefault,
                providerDefaultsMigrationVersion = 0,
            ).toAppSettings()
            assertFalse(settings.providerSelectionUserControlled, "历史默认集不推断为用户显式控制")
            assertTrue(
                settings.userDisabledProviderIds.isEmpty(),
                "历史默认集不得被推断出禁用项：$historicalDefault -> ${settings.userDisabledProviderIds}",
            )
        }
    }

    @Test
    fun legacyCurrentDefaultWithJamendoIsPreserved() {
        val saved = DEFAULT_ENABLED_PROVIDER_IDS
        val selection = legacyProviderSelectionFrom(saved)
        assertEquals(saved, selection.enabledProviderIds)
        assertTrue(selection.userDisabledProviderIds.isEmpty(), "当前默认集不应推断出任何禁用项")
        assertTrue(
            selection.enabledProviderIds.intersect(selection.userDisabledProviderIds).isEmpty(),
        )
    }

    @Test
    fun oldSnapshotCustomSetIsControlledAndNeverMarksJamendoDisabled() {
        // 老快照：v0，enabled 是自定义集合，也没有新字段。
        val legacy = PersistedSettingsV1(
            enabledProviderIds = setOf("netease", "qqmusic"),
            providerDefaultsMigrationVersion = 0,
        )
        val settings = legacy.toAppSettings()
        assertEquals(setOf("netease", "qqmusic"), settings.enabledProviderIds)
        assertTrue(
            settings.providerSelectionUserControlled,
            "K6.2.3.1：非空且不等于历史默认集的集合必须判定为用户自定义",
        )
        assertFalse("jamendo" in settings.userDisabledProviderIds, "jamendo 不得被推断为用户禁用")
        assertEquals(
            LEGACY_DEFAULT_ENABLED_PROVIDER_IDS - setOf("netease", "qqmusic"),
            settings.userDisabledProviderIds,
            "只推断历史默认集里缺失的来源",
        )
        assertTrue(
            settings.enabledProviderIds.intersect(settings.userDisabledProviderIds).isEmpty(),
            "enabled 与 userDisabled 不得冲突",
        )

        val migrated = migrateProviderDefaults(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = settings.providerDefaultsMigrationVersion,
            userControlled = settings.providerSelectionUserControlled,
            userDisabledProviderIds = settings.userDisabledProviderIds,
        )
        assertEquals(
            setOf("netease", "qqmusic"),
            migrated.enabledProviderIds,
            "K6.2.3.1：自定义集合不得因升级自动增加 jamendo",
        )
        assertTrue(
            migrated.enabledProviderIds.intersect(migrated.userDisabledProviderIds).isEmpty(),
            "迁移后仍不得冲突",
        )
    }

    @Test
    fun oldSnapshotEmptySetKeepsDisabledBaselineWithoutJamendo() {
        val legacy = PersistedSettingsV1(
            enabledProviderIds = emptySet(),
            providerDefaultsMigrationVersion = 0,
        )
        val settings = legacy.toAppSettings()
        assertTrue(settings.providerSelectionUserControlled)
        assertTrue(settings.enabledProviderIds.isEmpty())
        assertEquals(LEGACY_DEFAULT_ENABLED_PROVIDER_IDS, settings.userDisabledProviderIds)
        assertFalse("jamendo" in settings.userDisabledProviderIds)
    }

    @Test
    fun persistedConflictBetweenEnabledAndDisabledIsSanitizedOnLoad() {
        // 模拟 K6.2.2 可能写出的冲突快照：jamendo 既启用又在禁用名单里。
        val legacy = PersistedSettingsV1(
            enabledProviderIds = setOf("netease", "jamendo"),
            providerSelectionUserControlled = false,
            userDisabledProviderIds = setOf("bilibili", "jamendo"),
            providerDefaultsMigrationVersion = 1,
        )
        val settings = legacy.toAppSettings()
        assertEquals(setOf("netease", "jamendo"), settings.enabledProviderIds)
        assertEquals(setOf("bilibili"), settings.userDisabledProviderIds, "冲突项以启用为准，移出禁用名单")
        assertTrue(settings.enabledProviderIds.intersect(settings.userDisabledProviderIds).isEmpty())
    }

    @Test
    fun migrationNeverAddsUserDisabledProvider() {
        val migrated = migrateProviderDefaults(
            enabledProviderIds = setOf("netease", "qqmusic"),
            fromVersion = 0,
            userControlled = false,
            userDisabledProviderIds = setOf("jamendo"),
        )
        assertFalse("jamendo" in migrated.enabledProviderIds, "已明确禁用的来源不能被迁移重新启用")
        assertEquals(setOf("jamendo"), migrated.userDisabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, migrated.migrationVersion)
    }

    @Test
    fun migrationCleansConflictingDisabledEntry() {
        val migrated = migrateProviderDefaults(
            enabledProviderIds = setOf("netease", "jamendo"),
            fromVersion = 1,
            userControlled = true,
            userDisabledProviderIds = setOf("jamendo", "bilibili"),
        )
        assertEquals(setOf("netease", "jamendo"), migrated.enabledProviderIds)
        assertEquals(setOf("bilibili"), migrated.userDisabledProviderIds)
    }

    @Test
    fun autoEnableLxScriptRespectsExplicitAllDisabled() {
        // 用户显式关光全部音源：装脚本不能把 lxscript 偷偷打开。
        assertFalse(
            shouldAutoEnableLxScript(
                AppSettings(
                    enabledProviderIds = emptySet(),
                    providerSelectionUserControlled = true,
                    userDisabledProviderIds = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
                ),
            ),
            "显式关闭全部音源后，脚本安装不得自动启用 lxscript",
        )
    }

    @Test
    fun androidLegacyMatrixSurvivesPersistReloadAndMigrationWithoutConflicts() {
        // 组合测试：Android 旧存储读取 → AppSettings → 写盘 → 重启读回 → 一次性迁移。
        val cases: List<Pair<Set<String>?, Boolean>> = listOf(
            null to false, // 缺键：走默认集，允许迁移
            emptySet<String>() to true, // 显式空集：保持为空
            setOf("netease") to false, // 历史默认（最早）
            setOf("netease", "qqmusic", "bilibili") to false, // 历史默认（第一阶段）
            LEGACY_DEFAULT_ENABLED_PROVIDER_IDS to false, // 历史默认（v1 前）
            setOf("netease", "qqmusic") to true, // 用户自定义
        )
        cases.forEach { (saved, expectControlled) ->
            val selection = legacyProviderSelectionFrom(saved)
            assertEquals(expectControlled, selection.userControlled, "userControlled 判定错误：$saved")

            val initial = AppSettings(
                enabledProviderIds = selection.enabledProviderIds,
                providerSelectionUserControlled = selection.userControlled,
                userDisabledProviderIds = selection.userDisabledProviderIds,
            )
            // 写盘再读回（模拟重启）
            val reloaded = initial.toPersistedSettings().toAppSettings()
            assertEquals(initial.enabledProviderIds, reloaded.enabledProviderIds, "重启后启用集合不得变化：$saved")
            assertEquals(
                initial.userDisabledProviderIds,
                reloaded.userDisabledProviderIds,
                "重启后禁用名单不得变化：$saved",
            )
            // 迁移
            val migrated = migrateProviderDefaults(
                enabledProviderIds = reloaded.enabledProviderIds,
                fromVersion = 0,
                userControlled = reloaded.providerSelectionUserControlled,
                userDisabledProviderIds = reloaded.userDisabledProviderIds,
            )
            assertTrue(
                migrated.enabledProviderIds.intersect(migrated.userDisabledProviderIds).isEmpty(),
                "迁移后 enabled 与 userDisabled 冲突：$saved",
            )
            if (saved != null && saved.isEmpty()) {
                assertTrue(migrated.enabledProviderIds.isEmpty(), "显式空集迁移后仍为空：$saved")
                assertFalse("jamendo" in migrated.userDisabledProviderIds, "空集也不得把 jamendo 推断成禁用")
            } else if (expectControlled) {
                // 用户自定义集合：迁移不得擅自加入新默认源，也不得把 jamendo 推断成禁用。
                assertEquals(initial.enabledProviderIds, migrated.enabledProviderIds, "用户自定义集合不得被迁移改写：$saved")
                assertFalse("jamendo" in migrated.userDisabledProviderIds, "jamendo 不得出现在禁用名单：$saved")
            } else {
                assertTrue("jamendo" in migrated.enabledProviderIds, "未显式控制的用户应获得 jamendo：$saved")
                assertFalse("jamendo" in migrated.userDisabledProviderIds, "jamendo 不得出现在禁用名单：$saved")
            }
        }
    }

    @Test
    fun reEnablingProviderClearsItsDisabledRecord() {
        val disabled = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic", "jamendo"),
        )
        val preferences = ProviderCatalogPreferences(
            enabledProviderIds = disabled.enabledProviderIds,
            providerSelectionUserControlled = disabled.providerSelectionUserControlled,
            userDisabledProviderIds = disabled.userDisabledProviderIds,
        )
        val reEnabled = applyProviderToggle(
            settings = preferences,
            providerId = "qqmusic",
            enabled = true,
            availableProviderIds = available,
            defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue("qqmusic" in reEnabled.enabledProviderIds)
        assertFalse("qqmusic" in reEnabled.userDisabledProviderIds, "重新启用后必须清除禁用记录")
        assertTrue("jamendo" in reEnabled.userDisabledProviderIds, "其它禁用记录不受影响")
        assertTrue(reEnabled.enabledProviderIds.intersect(reEnabled.userDisabledProviderIds).isEmpty())
    }

    @Test
    fun remoteCatalogCannotExpandEnabledSet() {
        // 远端清单只是「可用列表」；它多出来的 id 不能被算进启用集合。
        assertEquals(
            setOf("netease"),
            normalizedEnabledProviderIds(
                configuredProviderIds = setOf("netease"),
                availableProviderIds = listOf("netease", "remote-evil", "remote-other"),
                defaultEnabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
                userControlled = true,
            ),
            "远端清单不能扩大本地启用集合",
        )
        // 未受控状态下也只会补默认集，不会补远端新增的 id。
        val fresh = normalizedEnabledProviderIds(
            configuredProviderIds = emptySet(),
            availableProviderIds = listOf("netease", "remote-evil"),
            defaultEnabledProviderIds = setOf("netease"),
            userControlled = false,
        )
        assertEquals(setOf("netease"), fresh, "首次初始化只认默认集，不认远端新增 id")
    }

    /**
     * K6.2.3.1 迁移矩阵：直接走真实 PersistedSettingsV1.toAppSettings() 与 migrateProviderDefaults()。
     *
     * 这里刻意不复用被测代码以外的推断逻辑，避免「测试自己说自己对」。
     */
    @Test
    fun persistedSnapshotMigrationMatrixMatchesK6231() {
        val cases = listOf<Triple<Set<String>?, Boolean, String>>(
            Triple(null, false, "缺键"),
            Triple(emptySet<String>(), true, "空集合"),
            Triple(setOf("netease"), false, "最早历史默认集"),
            Triple(setOf("netease", "qqmusic", "bilibili"), false, "第一阶段历史默认集"),
            Triple(LEGACY_DEFAULT_ENABLED_PROVIDER_IDS, false, "v1 前历史默认集"),
            Triple(setOf("netease", "qqmusic"), true, "自定义集合 A"),
            Triple(setOf("netease", "bilibili"), true, "自定义集合 B"),
        )

        cases.forEach { (saved, expectControlled, label) ->
            val settings = PersistedSettingsV1(
                enabledProviderIds = saved,
                providerDefaultsMigrationVersion = 0,
            ).toAppSettings()

            assertEquals(expectControlled, settings.providerSelectionUserControlled, "$label 的 userControlled 判定错误")
            assertEquals(saved ?: DEFAULT_ENABLED_PROVIDER_IDS, settings.enabledProviderIds, "$label 的启用集合被改写")
            assertFalse("jamendo" in settings.userDisabledProviderIds, "$label 不得把 jamendo 推断为禁用")
            assertTrue(
                settings.enabledProviderIds.intersect(settings.userDisabledProviderIds).isEmpty(),
                "$label 读回后 enabled/userDisabled 冲突",
            )

            val migrated = migrateProviderDefaults(
                enabledProviderIds = settings.enabledProviderIds,
                fromVersion = settings.providerDefaultsMigrationVersion,
                userControlled = settings.providerSelectionUserControlled,
                userDisabledProviderIds = settings.userDisabledProviderIds,
            )
            if (expectControlled || saved?.isEmpty() == true) {
                assertEquals(settings.enabledProviderIds, migrated.enabledProviderIds, "$label 的启用集合不得被迁移改写")
            } else {
                assertTrue("jamendo" in migrated.enabledProviderIds, "$label 属于未显式控制，应补入 jamendo")
            }
            assertFalse("jamendo" in migrated.userDisabledProviderIds, "$label 迁移后不得推断 jamendo 禁用")
            assertTrue(
                migrated.enabledProviderIds.intersect(migrated.userDisabledProviderIds).isEmpty(),
                "$label 迁移后 enabled/userDisabled 冲突",
            )
        }
    }

    @Test
    fun explicitNewFieldsOverrideLegacyInference() {
        // 新旧字段同时存在：新字段是权威，旧 enabled 集合不得再被重新推断覆盖。
        val settings = PersistedSettingsV1(
            enabledProviderIds = setOf("netease", "qqmusic"),
            providerSelectionUserControlled = false,
            userDisabledProviderIds = setOf("modeb"),
            providerDefaultsMigrationVersion = 0,
        ).toAppSettings()

        assertFalse(settings.providerSelectionUserControlled, "新字段 false 不得被旧集合推断覆盖")
        assertEquals(setOf("modeb"), settings.userDisabledProviderIds, "新字段禁用名单不得被旧集合推断覆盖")
        assertEquals(setOf("netease", "qqmusic"), settings.enabledProviderIds)

        val migrated = migrateProviderDefaults(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = settings.providerDefaultsMigrationVersion,
            userControlled = settings.providerSelectionUserControlled,
            userDisabledProviderIds = settings.userDisabledProviderIds,
        )
        assertTrue("jamendo" in migrated.enabledProviderIds, "新字段明确未受控时按默认迁移策略")
        assertEquals(setOf("modeb"), migrated.userDisabledProviderIds)
    }

    @Test
    fun customSetSurvivesWriteReloadAndMigrationUnchanged() {
        val loaded = PersistedSettingsV1(
            enabledProviderIds = setOf("netease", "bilibili"),
            providerDefaultsMigrationVersion = 0,
        ).toAppSettings()

        val reloaded = loaded.toPersistedSettings().toAppSettings()
        assertTrue(reloaded.providerSelectionUserControlled)
        assertEquals(loaded.enabledProviderIds, reloaded.enabledProviderIds, "写盘读回不得改变自定义集合")
        assertEquals(loaded.userDisabledProviderIds, reloaded.userDisabledProviderIds, "写盘读回不得改变禁用名单")

        val migrated = migrateProviderDefaults(
            enabledProviderIds = reloaded.enabledProviderIds,
            fromVersion = reloaded.providerDefaultsMigrationVersion,
            userControlled = reloaded.providerSelectionUserControlled,
            userDisabledProviderIds = reloaded.userDisabledProviderIds,
        )
        assertEquals(reloaded.enabledProviderIds, migrated.enabledProviderIds, "再次迁移不得改变自定义集合")
        assertFalse("jamendo" in migrated.enabledProviderIds)
        assertFalse("jamendo" in migrated.userDisabledProviderIds)

        val afterThirdRestart = reloaded.copy(
            enabledProviderIds = migrated.enabledProviderIds,
            providerDefaultsMigrationVersion = migrated.migrationVersion,
            userDisabledProviderIds = migrated.userDisabledProviderIds,
        ).toPersistedSettings().toAppSettings()
        assertEquals(migrated.enabledProviderIds, afterThirdRestart.enabledProviderIds)
        assertEquals(migrated.userDisabledProviderIds, afterThirdRestart.userDisabledProviderIds)
    }
}
