# K6.7 默认启用与迁移报告

日期：2026-12-18
分支：`work/android-community-discovery`
相关实现：
- `shared/src/commonMain/kotlin/org/feeluown/mobile/core/model/AppSettingsContracts.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/ProviderComposition.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/SearchProviderSelection.kt`

## 1. 默认配置 v4 结果

| 项 | 值 |
|---|---|
| `CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION` | **4** |
| `DEFAULT_ENABLED_PROVIDER_IDS` 数量 | **15** |
| `DEFAULT_PROVIDER_ORDER_IDS` 数量 | **17** |
| V4 新增默认启用 | `changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`（4 个） |
| 仅注册不默认启用 | `fish-music-openverse`（不在默认集、不在默认顺序） |
| 仅试听不默认启用 | `nianxin-preview`（不在默认集、不在默认顺序） |

### 1.1 默认启用集合（15 个）

```
netease, qqmusic, bilibili, modeb, jamendo,
changqing-independent, stellarwave-independent, yuanli-independent,
changqing-fma, nianxin-scottbuckley, qdy-opengameart,
changqing-internetarchive, tongyi-wikimedia,
yuningxi-incompetech, fish-music-openmusicarchive
```

### 1.2 默认搜索顺序（17 个）

```
netease, qqmusic, bilibili, lxscript, ytmusic, modeb, jamendo,
changqing-independent, stellarwave-independent, yuanli-independent,
changqing-fma, nianxin-scottbuckley, qdy-opengameart,
changqing-internetarchive, tongyi-wikimedia,
yuningxi-incompetech, fish-music-openmusicarchive
```

说明：`lxscript`、`ytmusic` 保留在顺序中但不在默认启用集合（既有设计：`lxscript` 空目录时不默认启用，`ytmusic` 因地区可用性保持可选）；`fish-music-openverse` 与 `nianxin-preview` 既不在默认集合也不在默认顺序。

## 2. 分段迁移集合

| 常量 | 内容 | 引入阶段 |
|---|---|---|
| `PROVIDER_DEFAULTS_ADDED_IN_V1` | `jamendo` | K6.5 前 |
| `PROVIDER_DEFAULTS_ADDED_IN_V2` | `changqing-independent`、`stellarwave-independent`、`yuanli-independent` | K6.5 |
| `PROVIDER_DEFAULTS_ADDED_IN_V3` | `changqing-fma`、`nianxin-scottbuckley`、`qdy-opengameart` | K6.6 |
| `PROVIDER_DEFAULTS_ADDED_IN_V4` | `changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive` | **K6.7** |

`LEGACY_DEFAULT_ENABLED_PROVIDER_SETS` 已追加 v3 时代默认集（`v0 + v1 + v2 + v3`），用于判断旧存储中的集合是否“恰好等于历史默认集”。

## 3. `migrateProviderDefaults` 迁移规则

签名：

```kotlin
fun migrateProviderDefaults(
    enabledProviderIds: Set<String>,
    fromVersion: Int,
    userControlled: Boolean = false,
    userDisabledProviderIds: Set<String> = emptySet(),
): MigratedProviderDefaults
```

规则：
1. `cleanDisabled = userDisabledProviderIds - enabledProviderIds`（启用与禁用冲突时以启用为准）。
2. `fromVersion >= 4`：原样返回，不重复补源。
3. `userControlled == true`：**不补入任何新默认源**，只把版本推进到 4，避免每次启动重试。
4. 未显式控制：按版本分段补入用户未明确禁用的新增源：
   - `fromVersion < 1`：补 `V1 + V2 + V3 + V4`；
   - `fromVersion < 2`：补 `V2 + V3 + V4`；
   - `fromVersion < 3`：补 `V3 + V4`；
   - `fromVersion < 4`：补 `V4`；
   - 每段均减去 `cleanDisabled`。
5. 返回 `enabledProviderIds` 与 `userDisabledProviderIds` 互斥。

### 3.1 迁移矩阵

| 旧版本 | 用户显式控制 | 结果 |
|---|---|---|
| v0（无版本字段/历史默认） | 否 | 补 V1+V2+V3+V4 中未被禁用的源，版本 → 4 |
| v1 | 否 | 补 V2+V3+V4，版本 → 4 |
| v2 | 否 | 补 V3+V4，版本 → 4 |
| v3 | 否 | 只补 V4 的 4 个新源，版本 → 4 |
| 任意 | 是 | 启用集合不变，只推进版本 → 4 |
| v4 | 任意 | 原样返回 |

### 3.2 关键保护

- **用户显式关闭不回补**：`userDisabledProviderIds` 中的源即使属于 V4 新增集合也不会被迁移重新启用（`v3UserDisabledV4SourceIsNeverReEnabledWhileOthersAreAdded`）。
- **显式全关保持全关**：`providerSelectionUserControlled=true` 且 `enabledProviderIds` 为空时，迁移不补任何源；`isProviderDisabledByUser()` 把所有未启用源视为用户关闭；搜索/播放/下载路径使用 `effectiveEnabledProviderIds()`，不回退默认集。
- **自定义集合不改写**：旧存储中非空且不等于任何历史默认集的集合判定为用户自定义（`userControlled=true`），升级不自动加入新源。
- **新旧意图字段并存**：`providerSelectionUserControlled` / `userDisabledProviderIds` 存在时以其为准，不按旧 `enabled` 集合重新推断覆盖。
- **冲突清理**：`sanitizeProviderSelection()` 把同时出现在启用与禁用名单的源以启用为准，移除冲突禁用项。
- **旧存储缺键**：走 `DEFAULT_ENABLED_PROVIDER_IDS`（15 个）且不标记用户控制。
- **空集保守处理**：旧存储为空集时视为用户显式控制，保持为空，并把 `LEGACY_DEFAULT_ENABLED_PROVIDER_IDS` 记入禁用名单，阻止自动启用路径重新打开。
- **历史默认集**：与 `LEGACY_DEFAULT_ENABLED_PROVIDER_SETS` 中任一集合完全一致时按“未显式控制”处理，允许迁移补入新默认源，且不推断任何禁用项（不会把 `jamendo` 推断为用户禁用）。
- **损坏恢复**：`conservativeRecoverySettings()` 保持空启用、标记用户控制、记录默认源为禁用、关闭自动更新，不猜测用户意图。

## 4. 生产注册与默认配置的关系

- `ProviderComposition` 已注册全部 5 个 K6.7 Provider：4 个默认启用源 + `fish-music-openverse`（仅注册）。
- 生产组合 Provider 总数 20；13 目标矩阵内已注册社区替代 Provider 12（含 `nianxin-preview` 与 `fish-music-openverse`）。
- 4 个新增默认源均为独立端点、独立解析器、独立来源身份，不复制其它曲库，不使用登录/会员/付费/DRM/卡密/硬编码凭据。
- 13 个历史候选的准入状态未放宽：8 个 `STATIC_BLOCKED`、1 个 `STATIC_NEEDS_REVIEW`（忆音）、4 个 `SOURCE_NOT_FOUND`；`defaultEligibleIds()` 与 `defaultExecutableIds()` 仍为空。

## 5. 测试覆盖

| 测试文件 | 覆盖点 |
|---|---|
| `shared/.../DefaultProviderConfigurationTest.kt` | 新装默认 15 源；V4 4 源存在；Openverse 不在默认集；版本 4；顺序含 4 新源且不含 Openverse |
| `shared/.../K66ProviderDefaultsRepositoryTest.kt` | 默认 15；`v3UserUpgradeAddsOnlyV4Defaults`；`v3UserDisabledV4SourceIsNeverReEnabledWhileOthersAreAdded`；Openverse 不默认 |
| `shared/.../K65ProviderDefaultsRepositoryTest.kt` | v4 语义下的升级/回补行为 |
| `shared/.../ProviderDefaultsMigrationTest.kt` | 分段迁移 v0/v1/v2/v3 → v4；显式控制不补；禁用不回补；版本推进 |
| `shared/.../ProviderSelectionIntentTest.kt` | 显式全关保持全关；意图字段优先；新源加入可用集合 |
| `shared/.../SearchProviderSelectionTest.kt` | 默认启用顺序为 15 个且顺序正确；显式全关不回退默认集 |
| `shared/.../K66CommunityProviderRegistrationTest.kt` | 迁移版本为 4 |
| `shared/.../K67CommunityProviderRegistrationTest.kt` | 生产注册、默认 15 / 顺序 17、V4 4 源顺序、Openverse 仅注册、矩阵与配置一致 |
| `provider/sourceupdate/.../K67TargetProgressMatrixTest.kt` | 默认启用 ID 与 V2/V3/V4 集合一致；Openverse/`nianxin-preview` 不在默认集 |

全量测试结果：1,860 用例，0 失败，0 错误，0 跳过（详见 `docs/k6-7-test-and-build-report.zh-CN.md`）。

## 6. 未改变项

- 远端 `master` 未改动，仍为 `fc05530c09966dedacb413168a1dc6fda0d3afe1`；
- 历史准入账本与 `defaultEligibleIds()` / `defaultExecutableIds()` 未改变；
- 未新增任何登录、会员、付费、DRM、卡密或下载授权能力；
- 未把 Openverse 或 `nianxin-preview` 加入默认启用集合。
