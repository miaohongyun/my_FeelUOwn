# K6.2.3 用户启用意图迁移补强与全关闭体验完善

> 日期：2026-12-16　基线：`8e6e4bc5c8dcd43c10cfeb81dfd261af58817719`
> 分支：`work/android-community-discovery`
> 性质：**设置数据迁移修正 + 用户体验完善 + 自动启用边界修复**。
> 本阶段**未执行任何第三方社区脚本**，未修改任何社区候选的准入状态，
> 未放宽 `SourceStaticPolicy` / Gateway / SSRF / 网络访问控制，未改 `master`。

## 0. 结论先行

| 验收项 | 结果 |
|---|---|
| 迁移前后不存在未解释的 enabled / userDisabled 冲突 | ✅ 新增 `sanitizeProviderSelection`，`enabled ∩ userDisabled = ∅` 有测试钉住 |
| 设置损坏不能静默重置用户启用意图 | ✅ 备份 → 旧设置 → 保守重置；无备份时不写回主快照；界面明确提示 |
| 分享链接不能静默永久启用用户关闭的来源 | ✅ 改为确认弹窗 + 一次性临时打开，持久化集合零改动 |
| 全部音源关闭时有清晰恢复入口 | ✅ 搜索页空状态 +「去开启音源」直达音源与账号设置 |
| 13 个社区候选没有任何一项被自动提升为默认资格 | ✅ `DEFAULT_ELIGIBLE = 0`，`defaultExecutableIds()` 仍恒为空 |
| 全部规定测试通过、平台构建如实记录 | ✅ 974 用例 0 失败；Android 主代码 + iOS 四目标 klib 通过（未做 framework link） |

## 1. 任务 A：修复旧版本迁移语义

### 1.1 Android 历史写入行为调查结论（如实记录）

- 当前仓库历史共 53 个提交；根提交 `6d92d0b`（2026-11-20）引入
  `AndroidAppSettingsStore.kt` 时**只包含读取器** `AndroidLegacySettingsLoader`，
  旧版本 Android 的写入代码不在本仓库历史中。
- 全仓搜索 `enabled_provider_ids` / `fuo_settings`：写入点只存在于当前读取器与测试，
  无法从代码证明旧版本：
  1. 是否每次保存任意设置都会写入 `enabled_provider_ids`；
  2. 首次启动是否自动写入默认集合；
  3. 用户主动调整音源是否有独立标记；
  4. 老版本空集合是否可能由系统或代码产生。
- 因此不能假设「键存在 = 用户主动调整过」。迁移规则改为
  **历史默认集合 + 保存内容 + 迁移版本**综合判断，并对无法可靠判断的情况记录策略与限制（见 1.2 / 1.4）。

### 1.2 历史默认集合基线

依据仓库文档与常量（`docs/FUOEVOLVE_PRIVATE_MUSIC_FIRST_PATCH.md`、
`PROVIDER_DEFAULTS_ADDED_IN_V1 = {jamendo}`）：

```kotlin
val LEGACY_DEFAULT_ENABLED_PROVIDER_IDS =
    DEFAULT_ENABLED_PROVIDER_IDS - PROVIDER_DEFAULTS_ADDED_IN_V1
    // = {netease, qqmusic, bilibili, modeb}

val LEGACY_DEFAULT_ENABLED_PROVIDER_SETS = listOf(
    setOf("netease"),                              // 第一阶段之前
    setOf("netease", "qqmusic", "bilibili"),       // 第一阶段
    LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,           // v1 迁移之前
)
```

`legacyProviderSelectionFrom()` 与 `PersistedSettingsV1.toAppSettings()` **共用同一套基线**：
推断禁用名单只用 `LEGACY_DEFAULT_ENABLED_PROVIDER_IDS`，
**绝不会把 v1 才加入默认集的 `jamendo` 推断成用户主动禁用**。

### 1.3 旧版本迁移矩阵

| 老数据形态 | `userControlled` | `enabled` | `userDisabled` | 一次性迁移 | 测试 |
|---|---|---|---|---|---|
| SharedPreferences 缺键 | `false` | 当前默认集（含 jamendo） | `∅` | 版本推进到 1（无变化） | `androidLegacyKeyPresenceDistinguishesEmptyFromUnset`、`legacyMissingEnabledKeyUsesDefaults` |
| 键存在 = 任一历史默认集 | `false`（无法证明用户动过） | 原集合 | `∅`（不推断禁用） | 补入 `jamendo` | `legacyDefaultSetIsNotTreatedAsExplicitUserControl`、`legacyHistoricalDefaultSnapshotsDoNotInferDisabledProviders` |
| 键存在 = 空集 | `true`（保守保留为空） | `∅` | `LEGACY_DEFAULT`（不含 jamendo） | 不补 | `legacyExplicitEmptySelectionIsNotRestored`、`oldSnapshotEmptySetKeepsDisabledBaselineWithoutJamendo` |
| 键存在 = 其它非空集合 | `true` | 原集合 | `LEGACY_DEFAULT - 原集合`（不含 jamendo） | 不补 | `androidLegacyKeyPresenceDistinguishesEmptyFromUnset`、`legacyNonEmptySelectionIsPreserved` |
| DataStore 老快照：`enabledProviderIds = null` | `false` | 当前默认集 | `∅` | 版本推进到 1 | `legacyMissingEnabledKeyUsesDefaults` |
| DataStore 老快照：非空（含历史默认集） | `false` | 原集合 | 历史默认集则 `∅`；否则 `LEGACY_DEFAULT - 原集合` | 补入 `jamendo` | `oldSnapshotInferenceNeverMarksJamendoDisabled`、`legacyNonEmptySelectionIsPreserved` |
| DataStore 老快照：空集 | `true` | `∅` | `LEGACY_DEFAULT` | 不补 | `legacyExplicitEmptySelectionIsNotRestored` |
| K6.2.2 写出的冲突快照（jamendo 同时 enabled + disabled） | 保持 | 原集合 | 移出与 enabled 冲突的项 | 不冲突 | `persistedConflictBetweenEnabledAndDisabledIsSanitizedOnLoad` |
| 用户主动重新启用某来源 | `true` | 原集合 + 该来源 | 移出该来源 | — | `reEnablingProviderClearsItsDisabledRecord`、`togglingProviderRecordsUserIntentAndDenyList` |
| 迁移遇到 `userDisabled` 含 jamendo | — | 不补 jamendo | 保留 | 版本推进 | `migrationNeverAddsUserDisabledProvider`、`migrationCleansConflictingDisabledEntry` |
| Android 组合链路（读取 → 写盘 → 重启读回 → 迁移） | 按上表 | 不丢失 | 不冲突 | 按上表 | `androidLegacyMatrixSurvivesPersistReloadAndMigrationWithoutConflicts` |

### 1.4 兼容性限制（必须说明）

1. 若旧版本在用户自定义后恰好保存了与历史默认集**完全相同**的集合，会被视为「未显式控制」，
   一次性迁移会补入 `jamendo`（与 K6.2.2 DataStore 路径既有语义一致）。
2. 若旧版本保存的是历史默认集之外、但其实是更早版本默认值的集合（例如其它组合），
   会按「用户自定义」保留且不补 `jamendo`（与 K6.2.2 Android 路径一致）。
3. 空集无法区分「用户主动关光」与「旧代码异常写入空集」：保守选择保持为空、不擅自重新启用。
4. 仓库历史中查不到旧 Android 写入代码，以上规则基于可验证的常量与文档，无法进一步证实旧写入行为。

### 1.5 不变量与冲突清理

- 新增 `sanitizeProviderSelection()`：`enabled ∩ userDisabled = ∅`，冲突时以 `enabled` 为准。
  在 `toAppSettings()` 末尾统一调用，覆盖旧快照、备份恢复与手工编辑数据。
- `migrateProviderDefaults()` 新增 `userDisabledProviderIds` 参数与返回值字段：
  - 不补入用户明确禁用的新增默认源；
  - 结果中的禁用名单先剔除与 `enabled` 冲突的项。
- `applyProviderDefaultsMigration()` 同步比较并回写 `userDisabledProviderIds`。
- `applyProviderToggle()` 重新启用时清除该来源的禁用记录，并在结果中保证互斥。
- `toPersistedSettings()` **始终写入** `userDisabledProviderIds`（含空集），
  与老快照的 `null`（无信息、需推断）区分，避免每次启动重新推断。
- `shouldAutoEnableLxScript()` 改用 `isProviderDisabledByUser()`：
  用户显式关闭全部音源时，装脚本也不会自动启用 lxscript。

## 2. 任务 B：设置损坏恢复保护

### 2.1 恢复顺序与策略

```
主快照损坏
  ├─ ① preserveCorrupted()：损坏原文另存到 app_settings_json_v1_corrupted（不改主键）
  ├─ ② readBackup()：读 app_settings_json_v1_backup（每次 write 同步镜像最近一次合法快照）
  │      └─ 成功 → RESTORED_FROM_BACKUP，写回带恢复记录的快照
  ├─ ③ legacyLoader.hasLegacySettings() 为 true → load() 旧设置
  │      └─ 成功 → RESTORED_FROM_LEGACY，写回带恢复记录的快照
  └─ ④ 无备份也无旧设置 → RESET_CONSERVATIVE
         · enabled 为空、userControlled=true、userDisabled=DEFAULT_ENABLED_PROVIDER_IDS
         · sourceAutoUpdateEnabled=false（恢复失败时不自动执行社区脚本）
         · **不写回主快照**（损坏原文已另存；等用户显式修改时再落盘）
```

- `loadOrMigrate()` 异常兜底（`launchSettingsInitialization.onFailure`）
  由「默认集全开」改为 `conservativeRecoverySettings()`，并写入 `recoveryNotice`。
- `SettingsState.recoveryNotice` 仅本次启动恢复时非空，`updateInternal` 保留到进程结束；
  设置页顶部与搜索页全部关闭空状态都会展示该提示。
- 持久化新增 `settingsRecoveryOutcome` / `settingsRecoveryVersion`（`PersistedSettingsV1` 可空字段），
  恢复成功后写回「迁移版本 + 恢复结果」。
- `SettingsSnapshotStore` 新增带默认实现的 `readBackup()` / `preserveCorrupted()`，
  `DataStoreSettingsSnapshotStore` 实现：
  - `write()` 同写主键与备份键；
  - `preserveCorrupted()` 把主键原文复制到隔离键，**不修改主键**。
- 平台旧存储可用性判定：Android 检查 `fuo_settings` 中任一已知设置键是否存在；
  iOS 检查 `NSUserDefaults` 中已知旧键是否存在（系统键不计入）。

### 2.2 恢复测试证据

| 场景 | 期望 | 测试 |
|---|---|---|
| 快照损坏但备份有效 | 从备份恢复；空集合仍为空；禁用名单不清空；记录 `RESTORED_FROM_BACKUP` + 版本；提示用户 | `corruptedPayloadRecoversFromValidBackupAndKeepsEmptySelection` |
| 快照损坏但旧设置可恢复 | 从旧存储恢复；记录 `RESTORED_FROM_LEGACY`；提示用户 | `corruptedPayloadRecoversFromLegacySettingsWhenBackupMissing` |
| 快照损坏但旧存储为空 | 不把空旧存储当恢复成功，走保守重置 | `corruptedPayloadIgnoresLegacyLoaderWithoutLegacyData` |
| 快照损坏且无备份 | 保守重置；不写回主快照；原文已另存；关闭脚本自动更新 | `corruptedPayloadWithoutBackupUsesConservativeRecoveryAndDoesNotOverwrite` |
| 恢复过程抛异常 | 保守设置兜底，不启用任何音源，提示用户 | `recoveryFailureFallsBackToConservativeSettings` |
| 恢复失败不扩大社区音源 | 保守设置 `enabled` 不含 lxscript、`sourceAutoUpdateEnabled=false` | 同上 + `autoEnableLxScriptRespectsExplicitAllDisabled` |
| 恢复后用户空集合保持为空 | 备份恢复与保守重置两种路径均保持为空 | `corruptedPayloadRecoversFromValidBackupAndKeepsEmptySelection`、`corruptedPayloadWithoutBackupUsesConservativeRecoveryAndDoesNotOverwrite` |
| 主键损坏仍可读备份 | DataStore 主键改坏，备份键仍返回原快照 | `corruptedMainSnapshotStillHasValidBackup` |
| 每次写入镜像备份 | `readBackup()` 等于最近一次写入 | `writeMirrorsBackupSnapshotForRecovery` |
| 保留损坏原文不改主键 | 隔离键有原文、主键不变 | `preserveCorruptedCopiesRawWithoutOverwritingMain` |

## 3. 任务 C：分享链接不得永久覆盖用户关闭选择

- 新增 `ShareProviderAccess` 与 `decideShareProviderAccess(settings, providerId)`：
  - 已启用 → `ALREADY_ENABLED`，直接打开；
  - 用户明确关闭过（在 `userDisabledProviderIds` 中，或显式关闭全部音源）→
    `TEMPORARY_USE_REQUIRES_CONSENT`；
  - 用户从未关闭过 → `AUTO_ENABLE_ALLOWED`（保留原有自动启用行为）。
- `SharedResourceActionPort` 新增 `providerPrompt` / `confirmTemporaryUse()` / `declineProviderPrompt()`。
- 新增 `ShareProviderConsentGate`（只做提示与一次性打开回调，**不接触任何持久化设置**）：
  - `request(resource)` → 弹出确认提示，不打开、不改设置；
  - `confirmTemporaryUse()` → 直接 `openResource(resource)` 一次，不写 `enabledProviderIds`，
    反馈「已临时打开…未更改音源设置」；
  - `decline()` → 不打开，反馈「已取消打开…音源保持关闭」。
- 新增 `SharedResourceProviderPromptDialog`（`AppGlobalOverlays`）：
  标题「音源已关闭」，按钮「临时打开」/「取消」，`onDismissRequest` 等价于拒绝。
- `enableProviderPermanently()` 仅用于 `AUTO_ENABLE_ALLOWED` 路径，并顺带清除该来源的禁用记录。

### 3.1 分享链接测试证据

| 场景 | 期望 | 测试 |
|---|---|---|
| 用户关闭某音源后打开对应分享链接 | 判定需确认，不直接打开，不改设置 | `userDisabledProviderRequiresConsent`、`confirmTemporaryUseOpensOnceAndLeavesPersistedSelectionUntouched` |
| 显式关闭全部音源 | 任何来源都需确认 | `explicitlyAllDisabledRequiresConsentForEveryProvider` |
| 用户同意临时使用 | 只打开一次，提示已关闭，设置不变 | `confirmTemporaryUseOpensOnceAndLeavesPersistedSelectionUntouched` |
| 用户拒绝重新启用 | 不打开，设置不变，pending 清空 | `decliningKeepsProviderClosedAndNeverOpens` |
| 临时操作结束后检查持久化集合 | `enabled` 不含该来源，`userDisabled` 仍含该来源 | 同上 |
| App 重启后仍保持关闭 | 写盘再读回仍是关闭状态 | 同上（`toPersistedSettings().toAppSettings()`） |
| 全部关闭时临时打开 | 不重新启用默认集，空状态仍在 | `temporaryUseOfAllDisabledSelectionDoesNotReEnableDefaults` |
| 已启用 / 从未关闭过 | 直接打开 / 沿用自动启用 | `enabledProviderOpensDirectly`、`neverDisabledProviderKeepsAutoEnableBehavior` |

## 4. 任务 D：全部音源关闭时的搜索空状态

- 修复 `searchProviderIdsForFeature()` / `hasSearchProvider()` 中
  `ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS }` 回退 ——
  全部关闭后搜索来源必须真的为空（首次安装的 `AppSettings()` 默认值本身就是默认集，不依赖该回退）。
- 新增 `AppSettings.isAllProvidersDisabled()`：
  **只看设置** `providerSelectionUserControlled && enabledProviderIds.isEmpty()`；
  与网络错误、搜索无结果、Provider 故障无关；未显式控制的空集合不算全部关闭。
- `SearchFeatureScreen` 新增 `allProvidersDisabled` / `recoveryNotice` 参数与
  `onOpenProviderSettings` 动作；`SearchRoute` 从 `SearchAppPort` 读取。
- 空状态（仅当 `allProvidersDisabled && searchScope != Local` 时显示）：
  - 标题：**所有音源都已关闭**
  - 说明：**开启至少一个音源后，才能搜索和播放音乐。**（若存在恢复提示会前置显示）
  - 按钮：**去开启音源** → 导航 `AppRoute.ProviderSettings`
- 新增路由 `AppRoute.ProviderSettings`：`SettingsFeatureScreen(openSourcesOnStart = true, onClose = onViewModel::onBack)`，
  窄屏直接进入「音源与账号」分类页，宽屏直接选中 Sources 面板；返回回到搜索页。
- 用户主动开启音源后：设置更新 → 返回搜索页重新组合，`allProvidersDisabled` 变 false，
  `searchProviderIdsForFeature()` 恢复返回启用来源。

### 4.1 空状态测试证据

| 场景 | 期望 | 测试 |
|---|---|---|
| 显式关闭全部音源 | 搜索来源为空、`hasSearchProvider` 为 false、`isAllProvidersDisabled` 为 true | `allDisabledSelectionProducesNoSearchProviders` |
| 默认设置 / 非空集合 / 未显式控制空集 | 均不判定为全部关闭 | `allDisabledFlagOnlyReflectsExplicitUserSelection` |
| 用户重新开启一个音源 | 空状态消失、搜索恢复该来源 | `reEnablingProviderRestoresSearch` |
| 文案面向普通用户 | 固定文案，不含准入/脚本/Provider/LX/隔离/BLOCK 等内部术语 | `allDisabledCopyIsFamilyFriendly` |

**UI 截图 / 设备 UI 测试：未执行**（仓库无 Compose UI 测试基建，本机无真机/模拟器）。
证据为状态判定与文案常量测试 + 各平台编译通过；不写成已完成真机界面验证。

## 5. 任务 E：默认启动资格保持严格

本阶段**未改动** `CommunityAdmission.kt` / `DefaultEligibility.kt` / 任何候选台账。
13 个社区候选准入状态前后完全一致：

| # | 候选 | 准入状态（前 → 后） |
|---|---|---|
| 1 | 长青 | `STATIC_BLOCKED` → `STATIC_BLOCKED` |
| 2 | 星澜 | `STATIC_BLOCKED` → `STATIC_BLOCKED` |
| 3 | 元力菌反编译版 | `SOURCE_NOT_FOUND` → `SOURCE_NOT_FOUND` |
| 4 | 念心 | `SOURCE_NOT_FOUND` → `SOURCE_NOT_FOUND` |
| 5 | 全豆要 | `STATIC_BLOCKED` → `STATIC_BLOCKED` |
| 6 | LX-玉宁熙 | `STATIC_BLOCKED` → `STATIC_BLOCKED` |
| 7 | 墨澜音乐源 | `SOURCE_NOT_FOUND` → `SOURCE_NOT_FOUND` |
| 8 | 星海音乐源 | `SOURCE_NOT_FOUND` → `SOURCE_NOT_FOUND` |
| 9 | 溯音 | `STATIC_BLOCKED` → `STATIC_BLOCKED` |
| 10 | 音乐下载器 V6 | `STATIC_NEEDS_REVIEW` → `STATIC_NEEDS_REVIEW` |
| 11 | 忆音 | `STATIC_NEEDS_REVIEW` → `STATIC_NEEDS_REVIEW` |
| 12 | 统一音乐源 | `SOURCE_NOT_FOUND` → `SOURCE_NOT_FOUND` |
| 13 | Fish-Music | `STATIC_BLOCKED` → `STATIC_BLOCKED` |

统计：`STATIC_BLOCKED` 6、`STATIC_NEEDS_REVIEW` 2、`SOURCE_NOT_FOUND` 5、`DEFAULT_ELIGIBLE` **0**。
既有测试 `noCandidateIsDefaultEligible`、`defaultExecutableIdsIsEmpty`、
`currentEligibilityYieldsNoExecutableProvider` 继续通过。

## 6. 测试与构建

### 6.1 实际执行结果（本机实跑）

| 套件 | 类 | 用例 | 失败 | 错误 |
|---|---|---|---|---|
| `:shared:desktopTest` | 88 | **438**（+26） | 0 | 0 |
| `:persistence:settings:desktopTest` | 1 | **6**（+3） | 0 | 0 |
| `:feature:providercatalog:desktopTest` | 1 | 5 | 0 | 0 |
| `:provider:sourceupdate:desktopTest` | 29 | 231 | 0 | 0 |
| `:androidApp:testDebugUnitTest` | 8 | 34 | 0 | 0 |
| `:provider:lxruntime:desktopTest` | 14 | 136 | 0 | 0 |
| `:provider:lxruntime:testAndroidHostTest` | 12 | 124 | 0 | 0 |

合计 **974 用例、0 失败**。新增用例分布：
`ProviderSelectionIntentTest` 14 → 25（+11）、`AppSettingsRepositoryTest` 12 → 16（+4）、
`SearchProviderSelectionTest` 3 → 7（+4）、`SharedResourceProviderConsentTest` 新增 7、
`SettingsPersistenceTest` 3 → 6（+3）。

### 6.2 编译结果

| 目标 | 结果 |
|---|---|
| `:shared:compileAndroidMain` | 通过 |
| `:provider:sourceupdate:compileAndroidMain` | 通过 |
| `:androidApp:compileDebugKotlin`（含 `testDebugUnitTest` 编译） | 通过 |
| `:shared:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:shared:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |

iOS 仅 klib 编译，**未做 framework link**，不能写成完整 iOS 构建通过。

### 6.3 未执行的项目（如实记录）

| 项 | 状态 | 原因 |
|---|---|---|
| Android SharedPreferences 仪器/真机迁移测试 | **未执行** | 无 Robolectric 基建与测试设备；迁移判定由共享纯函数测试覆盖，Android 读取器已编译通过 |
| 真机 / 模拟器 UI 验证与截图 | **未执行** | 无测试设备；空状态与确认弹窗为 Compose 代码，仅逻辑与文案常量测试 |
| iOS framework link / 模拟器测试执行 | **未执行** | Windows 无 macOS 工具链，仅到 klib 编译 |
| 第三方社区脚本执行 | **未执行**（且禁止） | 阶段红线 |

## 7. 修改文件

| 文件 | 改动 |
|---|---|
| `shared/…/core/model/AppSettingsContracts.kt` | 历史默认集基线、`SettingsRecoveryOutcome`、恢复提示文案、`sanitizeProviderSelection`、`isProviderDisabledByUser`、`conservativeRecoverySettings`、`migrateProviderDefaults` 支持禁用名单、`legacyProviderSelectionFrom` 重写、`SettingsState.recoveryNotice` |
| `shared/…/app/AppSettingsRepository.kt` | 损坏恢复流程、保守兜底、恢复记录读写、老快照推断改用历史基线、迁移同步禁用名单、`LegacyAppSettingsLoader.hasLegacySettings` |
| `persistence/settings/…/SettingsPersistence.kt` | `PersistedSettingsV1` 新增恢复结果/版本；`SettingsSnapshotStore` 新增 `readBackup` / `preserveCorrupted`；DataStore 实现主备同写与损坏原文保留 |
| `androidApp/…/AndroidAppSettingsStore.kt` | `AndroidLegacySettingsLoader` 实现 `hasLegacySettings()`（按已知设置键判定） |
| `androidApp/…/AndroidSettingsRepository.kt` | 直接传 `AndroidLegacySettingsLoader` |
| `shared/src/iosMain/…/IosAppSettingsStore.kt` | `IosLegacySettingsLoader` 实现 `hasLegacySettings()` |
| `shared/src/iosMain/…/IosSettingsRepository.kt` | 直接传 `IosLegacySettingsLoader` |
| `feature/providercatalog/…/ProviderCatalogFeature.kt` | `applyProviderToggle` 保证 enabled / userDisabled 互斥 |
| `shared/…/source/SourceUpdateHost.kt` | `shouldAutoEnableLxScript` 改用 `isProviderDisabledByUser` |
| `shared/…/app/SharedResourceActionController.kt` | `ShareProviderAccess`、`decideShareProviderAccess`、`ShareProviderConsentGate`、端口新增确认/拒绝、控制器改为确认后临时打开 |
| `shared/…/app/AppGlobalOverlays.kt` | 新增「音源已关闭」确认弹窗 |
| `shared/…/feature/search/SearchProviderSelection.kt` | 删除默认集回退；新增 `isAllProvidersDisabled()` 与空状态文案常量 |
| `shared/…/feature/search/SearchScreen.kt` | 全部关闭空状态与「去开启音源」入口 |
| `shared/…/app/AppFeaturePorts.kt` / `AppFeaturePortAdapters.kt` / `SearchRoute.kt` | 搜索端口新增全部关闭/恢复提示/打开音源设置 |
| `shared/…/app/AppState.kt` / `AppNavHost.kt` / `AppBackCoordinator.kt` / `AppShellComposition.kt` | 新增 `AppRoute.ProviderSettings` 直达音源与账号 |
| `shared/…/feature/settings/SettingsFeatureScreen.kt` / `SettingsFeatureController.kt` | 恢复提示条、`openSourcesOnStart`、`onClose`、UI 状态透传 `recoveryNotice` |
| `androidApp/…/AndroidAppContainer.kt`、`shared/src/desktopMain/…/DesktopAppHost.kt`、`shared/src/iosMain/…/IosAppHost.kt` | 搜索端口注入 `settingsState` |
| `shared/src/commonTest/…/ProviderSelectionIntentTest.kt` | 迁移矩阵与一致性测试（+11） |
| `shared/src/commonTest/…/AppSettingsRepositoryTest.kt` | 损坏恢复测试（+4，替换旧默认恢复断言） |
| `shared/src/commonTest/…/SearchProviderSelectionTest.kt` | 全部关闭与恢复测试（+4） |
| `shared/src/commonTest/…/SharedResourceProviderConsentTest.kt` | 新增分享链接确认测试（7） |
| `persistence/settings/src/commonTest/…/SettingsPersistenceTest.kt` | 备份/损坏原文测试（+3） |
| `docs/k6-2-3-intent-migration-and-all-disabled-ux.zh-CN.md` | 本报告 |
| `docs/README.md` | 文档索引 |

**`SourceStaticPolicy` / `CandidateNetworkPolicy` / `LxUrlSafety` / Gateway / 社区准入台账零改动。**

## 8. 提交与远端

- 基线：`8e6e4bc5c8dcd43c10cfeb81dfd261af58817719`
- 代码与报告提交：`ac3e7eb3bbad146484983c1cd3bec4f1e2f7a927`
- 文档 SHA 回填提交紧随其后；远端 `work/android-community-discovery` HEAD 以该回填提交为准
- `master`：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未改动、未合并）

## 9. 仍未解决

1. **旧 Android 写入行为无代码可证**：仓库历史缺少旧版写入器，迁移规则基于常量与文档推断，
   兼容性限制见 §1.4。
2. **域名审查仍无人签字**：13 条域名清单已备好，`REVIEWED` 必须由独立审查人确认。
3. **V6 仍未逐行审计**：1.82MB 超限，本阶段未放宽体积限制。
4. **5 个候选仍无字节**：元力菌、念心、墨澜、星海、统一。
5. **授权证据 0 条**：pdone / wzh15802 无 LICENSE；guoyue2010 为仓库级 Apache-2.0。
6. **UI 真机/截图验证未执行**：空状态与确认弹窗仅逻辑与文案测试。
7. **恢复提示无「已读/关闭」操作**：本次启动内一直显示，重启后如主快照已修复则不再提示。
8. **Android SharedPreferences 读取器缺仪器测试**：无 Robolectric 基建，仅纯函数与编译覆盖。

**K6.2.3 PASS 只代表用户启用意图和产品交互边界稳定，不代表社区音源已经通过接入审查。**
