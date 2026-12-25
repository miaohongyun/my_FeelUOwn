# K6.24-02 零配置默认源收敛与迁移

代码位置：`shared/src/commonMain/kotlin/org/feeluown/mobile/core/model/AppSettingsContracts.kt`、`shared/src/commonMain/kotlin/org/feeluown/mobile/app/AppSettingsRepository.kt`、`persistence/settings/src/commonMain/kotlin/org/feeluown/mobile/SettingsPersistence.kt`。

## 一、新旧默认集对照

| 项 | 旧（K6.22/HEAD） | 新（K6.24） |
|---|---|---|
| `DEFAULT_ENABLED_PROVIDER_IDS` | 17 个（3 中文平台 + 14 CC/延展源） | **4 个**：`stellarwave-aggregate`、`netease`、`qqmusic`、`bilibili`（主中文聚合源排第一） |
| `DEFAULT_PROVIDER_ORDER_IDS` | 21 个 | 24 个（前 4 为默认启用，其余保留排序但不默认启用） |
| 迁移版本 | `CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 6`（v1..v6 常量未动） | 新增独立 `PROVIDER_PRESET_MIGRATION_VERSION = 2` 与 `AppSettings.providerPresetMigrationVersion` |

从默认启用集移除的 14 个 CC/延展源：`modeb`、`jamendo`、`changqing-independent`、`stellarwave-independent`、`yuanli-independent`、`changqing-fma`、`nianxin-scottbuckley`、`qdy-opengameart`、`changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`、`suyin-audiomusic`、`music-downloader-v6-legal`。`quandouya-aggregate`、`publicweb-aggregate` 仍仅注册不默认启用，能力表保留以便用户手动开启。

`K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS` 集中列出 12 个开放目录 opt-in 源，供迁移逻辑判定与测试引用，不进入新装默认集。

## 二、一次性迁移规则（`migrateProviderPreset` + `applyProviderPresetMigration`）

- 在 `AppSettingsRepository.loadOrMigrate()` 中于 `applyProviderDefaultsMigration` 之后执行，与 v1..v6 历史迁移解耦；旧持久化 `PersistedSettingsV1.providerPresetMigrationVersion: Int? = null` 缺字段时视为 0。
- 全新安装（Missing 分支）直接写入最新 preset 版本与 4 个默认源。
- 普通老用户（`providerSelectionUserControlled = false`）：一次性收敛到新默认集并写版本号；不会把 CC 壳重新塞回。
- 手动控制用户（`providerSelectionUserControlled = true`）：只补入主中文聚合源 `stellarwave-aggregate`（若未手动关闭过），不覆盖其余自定义集合；用户手动关闭 `stellarwave-aggregate` 并保存后，版本号已更新，再次加载不会反复加回。
- 全关空集用户（`providerSelectionUserControlled = true` 且 `enabledProviderIds = emptySet()`）：保持空集，`effectiveEnabledProviderIds()` 仍为空集，不回退默认集。
- 修复 `legacyProviderSelectionFrom`：`normalized == DEFAULT_ENABLED_PROVIDER_IDS || normalized in LEGACY_DEFAULT_ENABLED_PROVIDER_SETS` 才按「未显式控制」处理，避免新默认集被误判为用户自定义而推断出禁用项。

## 三、普通用户可见显示名对照

| Provider ID | 旧显示名 | 新显示名 | 说明 |
|---|---|---|---|
| `stellarwave-aggregate` | 星澜聚合（合规聚合） | 在线音乐 | 去掉内部「合规聚合」术语 |
| `quandouya-aggregate` | 全豆要聚合（合规聚合） | 全豆要音乐 | 仅注册、默认关闭 |
| `publicweb-aggregate` | 公开网络聚合（合规聚合） | 公开网络音乐 | 仅注册、默认关闭 |

确定性测试：`shared/src/commonTest/kotlin/org/feeluown/mobile/ProviderPresetMigrationTest.kt`、`DefaultProviderConfigurationTest.kt`、`SearchProviderSelectionTest.kt`、`AppSettingsRepositoryTest.kt`、`K65/K66ProviderDefaultsRepositoryTest.kt`（后两者注入 `providerPresetMigrationVersion` 隔离新迁移）。
