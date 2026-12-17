# K6.5 默认启用、老用户迁移与用户关闭意图

> 阶段：K6.5 / D、G
> 工作分支：`work/android-community-discovery`
> 基线：`8dead1fb3ffa698ad15f5557e7df6695c06e6dba`（K6.4 完成点）
> 日期：2026-12-17

## 1. 结论

- 首次安装：默认启用集合为 8 个来源，其中 3 个是 K6.5 新增的已验收独立替代 Provider；
- 老用户：按迁移版本分段一次性补入，v0 用户补 v1 + v2，v1 用户只补 v2，v2 用户不再迁移；
- 用户明确关闭的来源：永远不会被升级、迁移、分享链接或后台目录重新打开；
- 用户关闭全部来源：升级后仍保持全部关闭，播放 / 下载 / 智能替换路径也不再回退默认集；
- 自定义集合用户：迁移只推进版本号，不补任何新增默认源。

## 2. 默认配置（v2）

```kotlin
// shared/src/commonMain/kotlin/org/feeluown/mobile/core/model/AppSettingsContracts.kt
val DEFAULT_ENABLED_PROVIDER_IDS = setOf(
    "netease", "qqmusic", "bilibili", "modeb", "jamendo",
    // K6.5：已通过真实搜索 / URL 重取 / 音频响应验证的独立替代 Provider。
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)

val DEFAULT_PROVIDER_ORDER_IDS = listOf(
    "netease", "qqmusic", "bilibili", "lxscript", "ytmusic", "modeb", "jamendo",
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)

const val CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 2
val PROVIDER_DEFAULTS_ADDED_IN_V1 = setOf("jamendo")
val PROVIDER_DEFAULTS_ADDED_IN_V2 = setOf(
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)
```

说明：

- 默认搜索顺序稳定可调：新源排在既有默认源之后，用户仍可通过 `providerOrderIds` 调整；
- `nianxin-preview`（30 秒试听）**不在**默认启用集、不在默认顺序、不在 v2 迁移集；
- 9 个未实现目标没有任何 Provider ID，自然不在默认配置中；
- `AppSettings.enabledProviderIds` / `providerOrderIds` 的默认值同步使用上述常量，因此首次安装直接是 8 个来源。

## 3. 历史默认集与旧存储意图推断

K6.5 修正了两处会随默认集扩大而失真的常量：

```kotlin
// K6.5 起固定为 v0 历史默认集，不能再用 DEFAULT - ADDED_IN_V1 计算，
// 否则会把 v2 新增源也算进历史基线。
val LEGACY_DEFAULT_ENABLED_PROVIDER_IDS: Set<String> =
    setOf("netease", "qqmusic", "bilibili", "modeb")

val LEGACY_DEFAULT_ENABLED_PROVIDER_SETS: List<Set<String>> = listOf(
    setOf("netease"),
    setOf("netease", "qqmusic", "bilibili"),
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
    // K6.5：v1 时代默认集（v0 + jamendo），否则 v1 用户快照会被误判成自定义集合而拿不到 v2 默认源。
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS + PROVIDER_DEFAULTS_ADDED_IN_V1,
)
```

旧存储意图推断 `legacyProviderSelectionFrom(saved)` 保持 K6.2.3 的规则：

| 旧存储内容 | 推断 | 结果 |
|---|---|---|
| 键不存在（`null`） | 未设置 | 用默认集（含 v2 新源）初始化，`userControlled=false` |
| 恰好等于某个历史默认集 | 无法证明用户手动改过 | `userControlled=false`，允许迁移补新源，不推断禁用项 |
| 空集 | 保守视为用户关闭全部 | `userControlled=true`，保持为空，禁用名单为历史默认集 |
| 其它非空值 | 用户自定义 | `userControlled=true`，保留选择，不补新源 |

三端旧存储语义对齐：

- **DataStore 快照**：`PersistedSettingsV1.toAppSettings()` 读取 `providerSelectionUserControlled` 与 `userDisabledProviderIds`，新字段存在时以新字段为准；
- **Android 旧 SharedPreferences**：`AndroidLegacySettingsLoader` 使用 `legacyProviderSelectionFrom(readStringSetOrNull(...))`，区分“键不存在”与“键存在但为空”；
- **iOS 旧 NSUserDefaults**：K6.5 修复 `IosLegacySettingsLoader`（`shared/src/iosMain/.../IosAppSettingsStore.kt`）原先 `readStringSet(...).ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS }` 会把用户显式空集回退默认集的问题，改为 `legacyProviderSelectionFrom(readStringSetOrNull(...))`，并新增私有 `readStringSetOrNull` 区分缺键与空集。

## 4. 分段迁移逻辑

```kotlin
fun migrateProviderDefaults(
    enabledProviderIds: Set<String>,
    fromVersion: Int,
    userControlled: Boolean = false,
    userDisabledProviderIds: Set<String> = emptySet(),
): MigratedProviderDefaults {
    val cleanDisabled = userDisabledProviderIds - enabledProviderIds
    if (fromVersion >= CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION) {
        return MigratedProviderDefaults(enabledProviderIds, fromVersion, cleanDisabled)
    }
    if (userControlled) {
        return MigratedProviderDefaults(
            enabledProviderIds = enabledProviderIds,
            migrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
            userDisabledProviderIds = cleanDisabled,
        )
    }
    var migratedEnabled = enabledProviderIds
    if (fromVersion < 1) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V1 - cleanDisabled)
    }
    if (fromVersion < 2) {
        migratedEnabled = migratedEnabled + (PROVIDER_DEFAULTS_ADDED_IN_V2 - cleanDisabled)
    }
    return MigratedProviderDefaults(
        enabledProviderIds = migratedEnabled,
        migrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        userDisabledProviderIds = cleanDisabled,
    )
}
```

仓库层 `PersistentAppSettingsRepository.applyProviderDefaultsMigration()`：

- 迁移结果与原状态一致时直接返回，不写盘；
- 有变化时写回快照，日志记录实际新增来源（`added=...`）；
- 全新安装写入快照时直接带 `CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION`，因此新装不触发迁移；
- 旧存储迁移来的用户保留其版本号，交给迁移补新增源。

### 场景对照表

| 场景 | 迁移前 | 迁移后 | 测试 |
|---|---|---|---|
| 全新安装 | 无快照 | 8 个默认源，v2，`userControlled=false`，写入 1 次 | `K65ProviderDefaultsRepositoryTest.freshInstallEnablesVerifiedK65ProvidersOutOfTheBox` |
| v0 老用户升级 | v0 默认集，version=0 | v0 + v1 + v2，version=2 | `v0UserUpgradeAddsV1AndV2DefaultsOnce` |
| 升级后关闭新源再重启 | 用户移除 `changqing-independent` 并加入禁用名单 | 保持关闭，不被迁移补回，其它源不受影响 | 同上 |
| v1 老用户升级 | v1 默认集，version=1 | v1 + v2，version=2 | `v1UserUpgradeOnlyAddsV2Defaults` |
| v1 用户已禁用某新源 | 禁用 `stellarwave-independent` | 不补回该源，补另外两个 v2 源 | `v1UserDisabledSourceIsNotReEnabledWhileOtherV2DefaultsAreAdded` |
| 用户已关闭全部 | 空集 + `userControlled=true` | 保持空集，禁用名单不变，version=2 | `allDisabledUserStaysAllDisabledAcrossUpgrade` |
| 自定义集合 | `{netease, qqmusic}` | 保持自定义，不补 v2 源，version=2 | `customSelectionNeverGetsK65Defaults` |
| 旧存储迁移用户 | legacy loader 返回 v1 默认集，version=0 | 补 v2 源 | `legacyLoaderUserGetsK65DefaultsOnUpgrade` |
| 已是最新版本 | version=2 | 原样返回，不写盘 | `ProviderDefaultsMigrationTest.freshInstallAlreadyAtCurrentVersionNeedsNoMigration` |
| 未来版本号 | version=3 | 原样返回，不降级 | `ProviderDefaultsMigrationTest.futureVersionIsLeftAlone` |
| 纯函数幂等 | 迁移一次后再关闭 | 版本已到 2，不再补回 | `ProviderDefaultsMigrationTest.migrationIsIdempotentSoUserCanDisableAfterwards` |

## 5. 显式全关不再回退默认集

K6.2.3 已修掉搜索路径的 `ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS }`；K6.5 发现播放与下载路径仍有同类残留，统一抽成：

```kotlin
// shared/.../feature/search/SearchProviderSelection.kt
fun AppSettings.effectiveEnabledProviderIds(): Set<String> =
    if (enabledProviderIds.isEmpty() && !providerSelectionUserControlled) {
        DEFAULT_ENABLED_PROVIDER_IDS
    } else {
        enabledProviderIds
    }
```

使用点：

- `PlaybackFeatureBinding.kt` → `toPlaybackFeatureSettings()`（由 `private` 改 `internal` 以便测试）；
- `DownloadFeatureFactory.kt` → `effectiveReplacementProviderIds()`（由 `private` 改 `internal` 以便测试）。

语义：

- 用户显式关闭全部（`providerSelectionUserControlled == true` 且集合为空）→ 播放、下载、智能替换都得到空集，不会偷偷按默认集工作；
- 未显式控制的空集合（异常或旧快照）→ 仍按默认集归一化。

测试：`K65ProviderDefaultsRepositoryTest.explicitAllDisabledNeverFallsBackToDefaultsInPlaybackOrDownloadPaths`。

## 6. 界面与用户可见文案

- 新增 Provider 通过 `ProviderInfo` 注册到 `ProviderComposition.providerInfos()`，音源管理界面按既有 `ProviderInfo` 列表自动展示，无需额外硬编码；
- 展示名均为中文用户可读，不含内部术语：
  - `长青替代 · Audius 开放曲库`
  - `星澜替代 · ccMixter 开放曲库`
  - `元力菌替代 · open.audio 开放曲库`
  - `念心替代 · Apple 30 秒试听`
- 试听 Provider 名称与标签都明确“30 秒试听”，不冒充完整曲目；
- 全部关闭空状态沿用 K6.2.3 的 `ALL_PROVIDERS_DISABLED_TITLE / MESSAGE / ACTION`，文案为“所有音源都已关闭 / 开启至少一个音源后，才能搜索和播放音乐。/ 去开启音源”；
- 社区发现页对内部状态的展示仍走 K6.2 的中文映射（如“静态阻断”），不直接展示 `STATIC_BLOCKED` / `DEFAULT_ELIGIBLE` 等枚举名；
- 分享链接边界未放宽：用户关闭的来源仍需确认后临时打开一次，不写持久化启用集合（K6.2.3.1 行为不变）。

## 7. 测试清单（本阶段相关）

| 测试类 | 用例数 | 覆盖 |
|---|---:|---|
| `DefaultProviderConfigurationTest` | 4 | 新装默认集 8 个、v2 新增源默认启用、默认顺序一致、`nianxin-preview` 不默认启用 |
| `ProviderDefaultsMigrationTest` | 8 | v0→v2、v1→v2、幂等、禁用不回补、显式控制、全关、未来版本、新装 |
| `K65ProviderDefaultsRepositoryTest` | 8 | 仓库级新装、升级、关闭后重启、全关、自定义、legacy loader、播放/下载不回退 |
| `ProviderSelectionIntentTest` | 28 | 旧存储意图推断（含 v2 可用源）、三端语义 |
| `SearchProviderSelectionTest` | 7 | 默认搜索源顺序为 8 个、显式全关不回退 |
| `K65CommunityProviderRegistrationTest` | 4 | 注册集合、默认集、顺序、v2 迁移与矩阵一致 |
| `ChangqingIndependentProviderRegistrationTest` | 3 | 长青在默认集、顺序、v2 迁移中 |
| `K65CommunitySearchToPlaybackFlowTest` | 5 | 生产仓库搜索 / 解析 / 单源失败隔离 |

## 8. 未完成与边界

- 未在真实 Android 设备上验证升级安装（旧版本 APK → 新版本 APK）的端到端迁移，仅有仓库级与纯函数级测试；
- iOS 侧仅完成 `compileKotlinIosArm64` / `compileKotlinIosSimulatorArm64` 与测试源码编译，未做 framework link 与真机运行；
- 未执行真实设备上的“全部关闭后重启应用”人工验收，已列入 `docs/k6-5-device-acceptance-prep.zh-CN.md` 清单。

## 9. 提交记录

- 代码与主体文档提交：`294835b08f022d1c1ca4dea66238c55f77456a42`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
