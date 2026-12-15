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

    private val available = listOf("netease", "qqmusic", "bilibili", "modeb", "jamendo", "lxscript")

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

        // 一次性迁移仍按原规则补新增默认源，不会把用户选择丢掉。
        val migrated = migrateProviderDefaults(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = 0,
            userControlled = settings.providerSelectionUserControlled,
        )
        assertEquals(setOf("netease", "jamendo"), migrated.enabledProviderIds, "迁移后必须仍保留用户选择")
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
            DEFAULT_ENABLED_PROVIDER_IDS,
            explicitEmpty.userDisabledProviderIds,
            "默认集里的音源都应记为「用户明确不要」",
        )

        val partial = legacyProviderSelectionFrom(setOf("netease"))
        assertEquals(setOf("netease"), partial.enabledProviderIds, "用户选择不能丢")
        assertTrue(partial.userControlled)
        assertEquals(
            DEFAULT_ENABLED_PROVIDER_IDS - "netease",
            partial.userDisabledProviderIds,
            "只把默认集里缺的记为明确关闭，不推断默认集之外的音源",
        )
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
}
