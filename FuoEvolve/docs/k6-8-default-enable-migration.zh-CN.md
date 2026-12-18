# K6.8 · 默认启用与迁移报告（v5）

## 1. v5 变更

| 项 | v4（K6.7） | v5（K6.8） |
|---|---|---|
| `CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION` | 4 | **5** |
| `PROVIDER_DEFAULTS_ADDED_IN_V5` | 无 | `{yiyin-chinesepop, xinghai-historical}` |
| 新安装默认启用 Provider | 15 | **17** |
| 默认搜索顺序 Provider | 17 | **19** |

新增 2 个源均完成 P1/P2 桌面真实验收（搜索 → 重取 → Range 206 → 本机 ffmpeg 10s 解码，经代理），进入新安装默认集合；`fish-music-openverse`（空结果/429）、`nianxin-preview`（30 秒试听）仍不默认、不占默认顺序。

## 2. 分段迁移规则

`migrateProviderDefaults()` 按 fromVersion 分段补入新增默认源（K6.8 追加 v4→v5）：

| 老版本 | 补入集合 |
|---|---|
| v0 | v1 + v2 + v3 + v4 + **v5** |
| v1 | v2 + v3 + v4 + **v5** |
| v2 | v3 + v4 + **v5** |
| v3 | v4 + **v5** |
| v4 | **v5** |
| v5 | 不补 |

`LEGACY_DEFAULT_ENABLED_PROVIDER_SETS` 追加 v4 时代默认集（v0+v1+v2+v3+v4），使从 v4 快照升级的用户被识别为"未显式控制"，一次性补入 v5 两源。

## 3. 用户意图保护（不回补 / 不覆盖 / 全关保持）

- **显式关闭不回补**：迁移只补 `PROVIDER_DEFAULTS_ADDED_IN_V5 - cleanDisabled`；v4 快照里被用户明确关闭的 `yiyin-chinesepop`/`xinghai-historical` 不会被重新启用（测试 `userDisabledV5SourceIsNeverReAddedByMigration` 覆盖，另一源仍正常补入）。
- **用户自定义集合不覆盖**：`userControlled=true` 时只推进版本号、不补任何新源（`explicitlyControlledUserIsNeverGivenV2Defaults` 等覆盖）。
- **全关保持全关**：`enabled` 为空且 `userControlled=true` 的快照升级后仍为空；`AppSettings.effectiveEnabledProviderIds()` 与 `isProviderDisabledByUser()` 保证分享链接等自动化路径不静默重新启用（`K6.2.3` 语义延续）。
- **幂等**：已是当前版本不再补入；用户升级后可自由关闭，重启不被补回。

## 4. 空壳/BLOCKED 不进默认

- 未完成目标（墨澜/溯音/V6）无 Provider、无空壳 ID，不在 `DEFAULT_ENABLED_PROVIDER_IDS`、`PROVIDER_DEFAULTS_ADDED_IN_V5` 或默认顺序中。
- 历史 BLOCKED 脚本准入未放宽：`CommunityAdmissionLedger.defaultEligibleIds()` 与 `DefaultEligibilityEvaluator.defaultExecutableIds()` 仍恒空；新增源是独立生产 Provider，与历史脚本执行集合解耦（测试断言覆盖）。

## 5. 多端存储语义一致

- 单一事实来源为 `AppSettingsContracts.kt` 的 `DEFAULT_ENABLED_PROVIDER_IDS` / `DEFAULT_PROVIDER_ORDER_IDS` / `migrateProviderDefaults()` / `legacyProviderSelectionFrom()` / `sanitizeProviderSelection()` / `AppSettings.effectiveEnabledProviderIds()`。
- Android（`IosLegacySettingsLoader` 对端等价逻辑）、Desktop、iOS 通过同一 KMP 契约读取/迁移；`SharedResourceActionChainTest`、`AppSettingsRepositoryTest`、`ProviderSelectionIntentTest`、`K65/K66/K67/K68ProviderDefaultsRepositoryTest` 覆盖快照往返、迁移、关闭/全关语义。
- 本阶段全量测试 2,724 用例 0 失败，含 Android Host 与 Desktop 两套设置仓储测试。

## 6. 涉及文件

- 生产：`shared/src/commonMain/.../core/model/AppSettingsContracts.kt`、`shared/src/commonMain/.../ProviderComposition.kt`。
- 测试：`DefaultProviderConfigurationTest`、`ProviderDefaultsMigrationTest`、`ProviderSelectionIntentTest`、`K65/K66ProviderDefaultsRepositoryTest`、`K67/K68CommunityProviderRegistrationTest`、`SearchProviderSelectionTest`、`AppSettingsRepositoryTest`、`K68CommunityProviderRegistrationTest`。
