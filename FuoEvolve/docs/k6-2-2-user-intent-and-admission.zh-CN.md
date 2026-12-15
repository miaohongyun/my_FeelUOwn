# K6.2.2 用户启用意图持久化与社区准入状态纠偏

> 日期：2026-12-14　基线：`87bf2679b9e2ecd668c3568d7a2cffaa62fd55d3`
> 分支：`work/android-community-discovery`
> 性质：**产品设置持久化修复 + 准入状态模型修正**。
> 本阶段**未执行任何第三方脚本**，未接入新音源，未放宽任何安全策略。

## 0. 结论先行

- **「用户关掉音源，重启又回来了」这个 bug 修好了**，根因不是某一处 `ifEmpty`，
  而是整套数据模型缺一个字段：**「从没配置过」和「用户显式关掉」在数据上长得一模一样**。
- 新增两个持久化字段：`providerSelectionUserControlled`（用户是否显式控制过）
  与 `userDisabledProviderIds`（用户明确说过不要的音源）。
- 空集合现在是**合法状态**：关掉全部音源、关掉最后一个音源，重启后都还是关的。
- 装社区脚本不再覆盖用户对 lxscript 的关闭选择。
- 准入状态语义修正：**V6（超限未审计）、忆音（域名未审查）从 `STATIC_BLOCKED`
  改为 `STATIC_NEEDS_REVIEW`** —— 没查完 ≠ 发现恶意行为。
- 有实质风险的 6 个（长青、星澜、全豆要、玉宁熙、溯音、Fish-Music）**维持 `STATIC_BLOCKED`**。
- 13 条仍然**没有任何一条**达到 `DEFAULT_ELIGIBLE`，`defaultExecutableIds()` 仍为空。

## 1. 任务 A：用户启用意图持久化

### 1.1 根因

```kotlin
// 修复前（四处同源）
enabledProviderIds = readStringSet(KEY_ENABLED_PROVIDER_IDS).ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS }
if (configured.isNotEmpty()) return configured          // 否则回落默认集
.ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS.intersect(providerMap.keys) }
if (status.installed.any { it.enabled }) enableLxProviderIfNeeded()   // 无条件加回 lxscript
```

四处都在用「**集合是不是空的**」判断「**用户有没有配置过**」。
于是「用户关掉全部」被读成「没配置过」，重启就把默认集塞回去。

### 1.2 新增的两个字段

| 字段 | 类型 | 语义 |
|---|---|---|
| `providerSelectionUserControlled` | `Boolean` | `false` = 从未显式设置，允许用默认集初始化；`true` = 以持久化值为准，**空集也合法** |
| `userDisabledProviderIds` | `Set<String>` | 用户**显式关闭**过的音源。用于阻止脚本安装等自动化路径重新打开 |

持久化层（`PersistedSettingsV1`）里两个字段都是**可空**的：
`null` 表示老快照没有这个信息，需要推断，而不是默认 `false`。

### 1.3 老数据怎么推断（保守策略）

| 老快照状态 | 推断 | 理由 |
|---|---|---|
| `enabledProviderIds == null`（键缺失） | `userControlled = false`，用默认集 | 全新安装 / 被系统清过，没有任何用户意图 |
| `enabledProviderIds == 空集` | `userControlled = true` | 默认集永远非空，空集只可能是用户自己关光的 |
| `enabledProviderIds` 非空 | `userControlled = false`（未知） | 可能是默认值也可能是用户改的，**不擅自推断** |
| 老 SharedPreferences 键不存在 | 同「键缺失」 | 用 `getStringSet(key, null)` 判断 key 是否存在，而不是读出来的集合 |
| 老 SharedPreferences 键存在（含空） | `userControlled = true` | 键存在即用户动过 |

`userDisabledProviderIds` 对老快照的推断：`DEFAULT_ENABLED_PROVIDER_IDS - savedEnabled`，
**只反推默认集之内**的音源（lxscript 不在默认集里，老数据无从判断，不瞎猜）。

### 1.4 迁移规则的变化

`migrateProviderDefaults` 增加 `userControlled` 参数：

| 情况 | 行为 |
|---|---|
| `userControlled = false`（老用户，从未显式设置） | 照旧：一次性补入 `jamendo`，版本号 +1 |
| `userControlled = true`（用户显式控制过） | **不补任何音源**，只推进版本号避免每次启动重试 |

也就是说：升级不会把用户关掉的音源加回来，也不会把新默认源硬塞给已经自定义过的用户。

### 1.5 行为对照

| 场景 | 修复前 | 修复后 |
|---|---|---|
| 首次安装（无任何设置） | 启用默认集 | 启用默认集（不变） |
| 用户关掉单个音源 | 重启后仍关闭（非空路径本来就对） | 重启后仍关闭 |
| 用户关掉**全部**音源 | **重启后被塞回默认集** | 保持空集 |
| 用户关掉**最后一个**音源 | UI 静默拒绝，用户以为关了 | 允许，结果为空集 |
| 老版本非空配置升级 | 保留选择 + 补 jamendo | 保留选择 + 补 jamendo（不变） |
| 老版本**显式空集**升级 | **恢复默认集** | 保持空集 |
| 老版本缺设置键 | 默认集 | 默认集（不变） |
| 装已批准脚本 | 无条件把 lxscript 加回启用集 | 用户显式关过则不加 |
| 远端社区清单刷新 | 不改启用集合 | 不改启用集合（不变） |
| Repository 收到空集合 | **回退成默认集** | 真的空 |

### 1.6 改动点

| 文件 | 改动 |
|---|---|
| `persistence/settings/…/SettingsPersistence.kt` | `PersistedSettingsV1` 增加两个可空字段 |
| `shared/…/core/model/AppSettingsContracts.kt` | `AppSettings` 增加两个字段；`migrateProviderDefaults` 增加 `userControlled`；新增 `legacyProviderSelectionFrom` |
| `shared/…/app/AppSettingsRepository.kt` | 读写两个新字段；老快照推断；迁移传 `userControlled` |
| `androidApp/…/AndroidAppSettingsStore.kt` | 用「键是否存在」判断，不再 `ifEmpty { DEFAULT }` |
| `feature/providercatalog/…/ProviderCatalogFeature.kt` | `normalizedEnabledProviderIds` / `updatedEnabledProviderIds` 增加 `userControlled`；允许关掉最后一个；新增 `applyProviderToggle` |
| `shared/…/provider/ProviderCatalogFeatureFactory.kt` | 偏好端口映射两个新字段；包装函数透传 `userControlled` |
| `shared/…/provider/KotlinProviderRepository.kt` | 删除 `ifEmpty` 回退；新增测试用快照访问器 |
| `shared/…/source/SourceUpdateHost.kt` | 抽出 `shouldAutoEnableLxScript` 并接入 |

## 2. 任务 B：准入状态语义修正

### 2.1 判据

`SourceStaticPolicy` 的 BLOCK 规则里，有两类命中**不代表发现恶意行为**：

| 规则 | 含义 | 归类 |
|---|---|---|
| `undeclared-host` | 域名不在独立审查清单里 —— 通常只是**还没人审过** | 流程缺口 |
| `oversized` | 文件超过扫描上限 —— **没逐行读过** | 流程缺口 |

`K621StaticReviewer` 新增 `PROCESS_GAP_RULES`：

```kotlin
private val PROCESS_GAP_RULES = setOf("undeclared-host", "oversized")

outcome = when {
    blockRules.any { it !in PROCESS_GAP_RULES } -> STATIC_BLOCKED   // 实质阻断
    auditFindings.any { it.severity == BLOCK }  -> STATIC_BLOCKED   // 审计层实质发现
    blockRules.isNotEmpty()                     -> STATIC_NEEDS_REVIEW
    ...
}
```

### 2.2 13 个候选最新准入状态

| # | 候选 | 准入状态 | 变化 | 说明 |
|---|---|---|---|---|
| 1 | 长青 | `STATIC_BLOCKED` | 不变 | 会员绕过 + 混淆（219 个 hex 常量） |
| 2 | 星澜 | `STATIC_BLOCKED` | 不变 | 卡密 + 3 处内嵌凭据 |
| 3 | 元力菌反编译版 | `SOURCE_NOT_FOUND` | 不变 | 无原始来源 |
| 4 | 念心 | `SOURCE_NOT_FOUND` | 不变 | 原地址 404，镜像版本不同 |
| 5 | 全豆要 | `STATIC_BLOCKED` | 不变 | 会员绕过 |
| 6 | LX-玉宁熙 | `STATIC_BLOCKED` | 不变 | 字符串表 + 控制流扁平化混淆 |
| 7 | 墨澜音乐源 | `SOURCE_NOT_FOUND` | 不变 | 原地址 404，镜像版本不同 |
| 8 | 星海音乐源 | `SOURCE_NOT_FOUND` | 不变 | 原地址 404，镜像体积不同 |
| 9 | 溯音 | `STATIC_BLOCKED` | 不变 | 内嵌 API Key |
| 10 | 音乐下载器 V6 | `STATIC_NEEDS_REVIEW` | **BLOCKED → NEEDS_REVIEW** | 1.82MB 超限未逐行审计，**未发现恶意行为** |
| 11 | 忆音 | `STATIC_NEEDS_REVIEW` | **BLOCKED → NEEDS_REVIEW** | 无混淆/凭据/绕过，仅域名 `music.3e0.cn` 未独立审查 |
| 12 | 统一音乐源 | `SOURCE_NOT_FOUND` | 不变 | 未找到可验证来源 |
| 13 | Fish-Music | `STATIC_BLOCKED` | 不变 | 47,587 处 `_0x` 混淆 |

统计：`STATIC_BLOCKED` 6、`STATIC_NEEDS_REVIEW` 2、`SOURCE_NOT_FOUND` 5、其余 0。

### 2.3 状态转换规则（已落地，有测试）

| 从 | 允许到 |
|---|---|
| `STATIC_BLOCKED` | **只有 `REJECTED`** —— 重新下载、重新扫描、域名白名单变更都不解封 |
| `STATIC_NEEDS_REVIEW` | `STATIC_BLOCKED` / `STATIC_CLEAN_QUARANTINED` / `REJECTED` |
| `STATIC_CLEAN_QUARANTINED` | `RUNTIME_COMPATIBLE`（需带齐证据）/ `REJECTED` |
| `DEFAULT_ELIGIBLE` | `REJECTED` |

状态变更的可追溯字段：`K621AuditRecord` 新增 `reviewedAt`（审查时间）与
`reviewVersion`（规则版本，本阶段为 `K6.2.2`），配合原有的 `sha256` / `note` / `auditFindings`
构成「证据 + SHA + 时间 + 原因 + 版本」五件套。

## 3. 任务 C：默认资格保持 fail-closed

未改动资格模型，仅确认现状：

| 检查项 | 结果 |
|---|---|
| `DefaultEligibilityEvaluator.evaluateAll()` | 13 条，`eligible` 全为 false |
| `defaultExecutableIds()` | **空列表** |
| 无授权证据 → 不可默认启用 | 保持（13 条 `LICENSE_EVIDENCE` 均缺失） |
| 无原作者来源 → 不可默认启用 | 保持 |
| 无独立域名审核 → 不可默认启用 | 保持（`INDEPENDENT_DOMAIN_REVIEW` 0 条） |
| 远端清单不能扩大默认执行列表 | 保持（`DefaultProviderSelectionPolicy` 测试未改动） |

## 4. 任务 D：测试

### 4.1 要求的 13 项与落点

| # | 要求 | 用例 |
|---|---|---|
| 1 | 首次安装初始化一次默认集合 | `freshInstallInitializesDefaultSetOnce` |
| 2 | 关闭单个音源重启仍关闭 | `disabledProviderStaysDisabledAfterRestart` |
| 3 | 关闭全部音源空集持久化可读 | `emptySelectionRoundTripsThroughPersistence` / `emptySelectionIsNotRestoredToDefaults` |
| 4 | 老版本非空配置迁移不丢选择 | `legacyNonEmptySelectionIsPreserved` |
| 5 | 老版本显式空集合不恢复默认 | `legacyExplicitEmptySelectionIsNotRestored` |
| 6 | 新版本意图标记重启不变 | `userControlledFlagRoundTripsUnchanged` |
| 7 | 装脚本不自动启用已关闭 lxscript | `lxscriptInstallNeverReenablesUserDisabledSource` |
| 8 | Repository 收到空集合实际为空 | `repositoryHonorsEmptyEnabledSet` |
| 9 | 远端清单刷新不扩大启用集合 | `remoteCatalogCannotExpandEnabledSet` |
| 10 | `NEEDS_REVIEW` 与 `BLOCKED` 转换不同 | `needsReviewAndBlockedHaveDifferentTransitions` |
| 11 | V6 超限未审计不报成恶意代码 | `v6IsOversizedNotMalicious` / `processGapCandidatesAreNotLabelledAsBlocked` |
| 12 | 忆音域名未审查不报成实质风险 | `processGapCandidatesAreNotLabelledAsBlocked` / `processGapCandidatesStayPendingNotBlocked` |
| 13 | 已 BLOCK 不能因重扫解除 | `staticBlockedOnlyEscapesToRejected` / `substantiveRiskCandidatesStayBlocked` |

另外补了：`legacyMissingEnabledKeyUsesDefaults`、`androidLegacyKeyPresenceDistinguishesEmptyFromUnset`、
`togglingProviderRecordsUserIntentAndDenyList`、`lastProviderCanBeDisabled`、
`staticStageNeedsNoEvidenceButRuntimeDoes`、`blockedCandidatesRemainBlocked`、
`everyRecordCarriesReviewVersionAndTimestamp`、`processGapCandidatesAreNotLabelledAsBlocked`。

### 4.2 实际执行结果（本机实跑）

| 套件 | 类 | 用例 | 失败 | 错误 |
|---|---|---|---|---|
| `:provider:sourceupdate:desktopTest` | 29 | **231** | 0 | 0 |
| `:shared:desktopTest` | 87 | **412** | 0 | 0 |
| `:feature:providercatalog:desktopTest` | 1 | **5** | 0 | 0 |
| `:androidApp:testDebugUnitTest` | 8 | **34** | 0 | 0 |

合计 **682** 用例、0 失败。shared 由 398 → 412（+14 新增 `ProviderSelectionIntentTest`），
sourceupdate 由 224 → 231（+7 语义修正用例）。

### 4.3 未执行的项目（如实记录）

| 项 | 状态 | 原因 |
|---|---|---|
| `:provider:lxruntime:*` 测试 | **未重跑** | 本阶段未改动该模块 |
| 真机/模拟器 UI 验证 | **未执行** | 无测试设备；`setProviderEnabled` 只做了纯逻辑测试 |
| iOS framework link | **未执行** | Windows 无 macOS 工具链，只到 klib 编译 |
| 第三方脚本执行 | **未执行**（且禁止） | 阶段红线 |

## 5. Android / Desktop / iOS 持久化证据

| 平台 | 证据 |
|---|---|
| Android | `AndroidAppSettingsStore` 改用 `getStringSet(key, null)` 区分缺键与空集，由 `legacyProviderSelectionFrom` 统一翻译；语义由 `androidLegacyKeyPresenceDistinguishesEmptyFromUnset` 覆盖 |
| Desktop / 共用 | `PersistedSettingsV1` 读写由 `toPersistedSettings` / `toAppSettings` 覆盖，`emptySelectionRoundTripsThroughPersistence` 直接跑「写盘→读回」 |
| iOS | 同一份 commonMain 代码，`compileKotlinIosArm64` / `compileTestKotlinIosArm64` 编译通过（仅 klib，**未做 framework link**） |

## 6. 编译结果

| 目标 | 结果 |
|---|---|
| `:provider:sourceupdate:compileAndroidMain` | 通过 |
| `:shared:compileAndroidMain` | 通过 |
| `:androidApp:testDebugUnitTest`（含 debug 主代码编译） | 通过 |
| `:shared:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:shared:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |

iOS 仅 klib 编译，**未做 framework link**，不能写成完整 iOS 构建通过。

## 7. 修改文件

| 文件 | 改动 |
|---|---|
| `persistence/settings/…/SettingsPersistence.kt` | 两个可空持久化字段 |
| `shared/…/core/model/AppSettingsContracts.kt` | `AppSettings` 两字段、迁移参数、`legacyProviderSelectionFrom` |
| `shared/…/app/AppSettingsRepository.kt` | 读写、老快照推断、迁移接线 |
| `androidApp/…/AndroidAppSettingsStore.kt` | 键存在性判断 |
| `feature/providercatalog/…/ProviderCatalogFeature.kt` | 归一化/开关逻辑、`applyProviderToggle` |
| `shared/…/provider/ProviderCatalogFeatureFactory.kt` | 偏好端口映射 |
| `shared/…/provider/KotlinProviderRepository.kt` | 去掉空集合回退 |
| `shared/…/source/SourceUpdateHost.kt` | `shouldAutoEnableLxScript` |
| `provider/sourceupdate/…/CommunityStaticReaudit.kt` | 过程缺口判 `NEEDS_REVIEW`；审查时间/版本 |
| `provider/sourceupdate/…/CommunityAdmission.kt` | V6/忆音状态修正；语义注释 |
| `provider/sourceupdate/src/desktopTest/…/K62StaticAuditHarness.kt` | 去掉测试顺序依赖，报告改名 K6.2.2 |
| `provider/sourceupdate/src/commonTest/…/CommunityStaticReauditTest.kt` | +5 用例 |
| `provider/sourceupdate/src/commonTest/…/CommunityAdmissionTest.kt` | +4 用例 |
| `shared/src/commonTest/…/ProviderSelectionIntentTest.kt` | 新增 14 用例 |
| `shared/src/commonTest/…/P2ParityPolicyTest.kt` | 更新「最后一个音源可关闭」 |
| `feature/providercatalog/src/commonTest/…/ProviderCatalogFeatureTest.kt` | 同上 |
| `docs/k6-2-2-user-intent-and-admission.zh-CN.md` | 本报告 |
| `docs/k6-2-1-static-reaudit.zh-CN.md` | 顶部补 K6.2.2 修正说明 |
| `docs/README.md` | 文档索引 |

**`SourceStaticPolicy` / `CandidateNetworkPolicy` / `LxUrlSafety` / Gateway 零改动。**

## 8. 验收对照

| 验收项 | 结果 |
|---|---|
| 用户显式关闭的音源重启后绝不自动恢复 | ✅ `disabledProviderStaysDisabledAfterRestart` |
| 空集合在 Android、Desktop 设置层都能正确持久化 | ✅ 两侧均有用例 |
| lxscript 安装行为不再覆盖用户显式关闭意图 | ✅ `shouldAutoEnableLxScript` |
| V6、忆音等流程缺口不再与实质风险混为一谈 | ✅ `STATIC_NEEDS_REVIEW` |
| 明确 BLOCK 的来源仍然被阻断 | ✅ 6 条 `STATIC_BLOCKED` |
| 13 个候选无一被自动提升为 `DEFAULT_ELIGIBLE` | ✅ `defaultExecutableIds()` 为空 |
| 全部规定测试通过，平台编译结果如实记录 | ✅ 682 用例 0 失败；iOS 仅 klib |

**本阶段 PASS 只代表用户设置语义和准入状态模型正确，不代表社区音源已经可用或获准默认启动。**

## 9. 仍未解决

1. **域名审查仍无人签字**：13 条域名清单已备好，`REVIEWED` 必须由独立审查人确认。
   忆音要走到 `STATIC_CLEAN_QUARANTINED`，只差 `music.3e0.cn` 这一条人工审查。
2. **V6 仍未逐行审计**：1.82MB 超限，本阶段未放宽体积限制。
3. **5 个候选仍无字节**：元力菌、念心、墨澜、星海、统一。
4. **授权证据 0 条**：pdone / wzh15802 无 LICENSE；guoyue2010 为仓库级 Apache-2.0。
5. **UI 没有「已全部关闭」的提示**：关掉全部音源后搜索为空，目前只有空列表，没有引导文案。
6. **`SharedResourceActionController.ensureProviderReady`** 在用户打开分享链接时仍会自动启用对应音源；
   这是用户主动动作，本阶段未改，如需「显式关闭后分享链接也不启用」需另立变更。
