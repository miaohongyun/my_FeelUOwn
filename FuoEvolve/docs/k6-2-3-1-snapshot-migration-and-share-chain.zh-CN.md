# K6.2.3.1 旧快照迁移纠偏与分享链接真实链路验收

> 日期：2026-12-16　基线：`1d4e8b475fe3e8eb38637c27a25ff04c7aa6f036`
> 分支：`work/android-community-discovery`
> 性质：**迁移缺陷修复 + 回归测试补强 + 分享链接真实调用链验收**。
> 本阶段未执行任何第三方社区脚本，未改变 13 个候选的准入状态，未放宽静态扫描、
> SSRF、Gateway、域名白名单，未增加会员/付费/登录/DRM 绕过能力，未修改 `master`。

## 0. 结论先行

| 验收项 | 结果 |
|---|---|
| 旧快照非空自定义集合判定为 `userControlled=true` | ✅ `{netease, qqmusic}`、`{netease, bilibili}` 均由真实 `PersistedSettingsV1.toAppSettings()` 判定 |
| 自定义集合升级后不被擅自加入 Jamendo | ✅ 写盘 → 读回 → 再次迁移均保持原集合 |
| 历史默认集合仍按未显式控制处理 | ✅ 三个历史默认集均允许一次性补入 Jamendo，且不推断禁用 |
| 空集保持全部关闭、缺键走默认策略 | ✅ 矩阵测试覆盖 |
| 新字段明确存在时优先于旧集合推断 | ✅ `providerSelectionUserControlled=false` / `userDisabledProviderIds` 不被覆盖 |
| `enabled ∩ userDisabled = ∅` | ✅ 读回、迁移、备份恢复后均检查互斥 |
| 分享链接走真实 Controller 调用链 | ✅ `createSharedResourceActionPort` + 可记录详情页 Owner，非仅 `ShareProviderConsentGate` 单测 |
| 临时打开失败显示真实失败、不伪造成功 | ✅ 修复 `ShareProviderConsentGate.confirmTemporaryUse()` 异常路径 |
| 设置损坏恢复不扩大启用范围 | ✅ 备份保留自定义集合、备份损坏回退旧设置、无备份无旧设置保守关闭 |
| 13 候选状态与默认资格不变 | ✅ `DEFAULT_ELIGIBLE=0`，`defaultExecutableIds()` 恒为空 |
| 全量测试与编译 | ✅ 985 用例、0 失败；Android 主代码与 Debug Kotlin 通过；iOS 四个 klib 目标通过 |
| 本阶段判定 | **PASS（仅限 K6.2.3.1 范围）**；不代表社区音源已通过接入审查 |

## 1. 任务 A：修复旧快照自定义集合误判

### 1.1 根因

K6.2.3 在 `legacyProviderSelectionFrom()` 中已把「非空且不属于历史默认集合」判定为显式用户自定义，
但 `PersistedSettingsV1.toAppSettings()` 的本地推断逻辑写成了：

```kotlin
val inferredControlled: Boolean = when {
    savedEnabled == null -> false
    normalizedSaved.isNullOrEmpty() -> true
    matchesHistoricalDefault -> false
    else -> false // 错误：自定义集合也被当成未显式控制
}
```

结果：DataStore 旧快照如果保存了 `{netease, qqmusic}` 这类自定义集合，
会被判定为未显式控制，随后 `migrateProviderDefaults()` 自动补入 `jamendo`，
违反「用户自定义集合不得因升级自动增加新来源」。

### 1.2 修复

文件：`shared/src/commonMain/kotlin/org/feeluown/mobile/app/AppSettingsRepository.kt`

```kotlin
val inferredControlled: Boolean = when {
    savedEnabled == null -> false
    normalizedSaved.isNullOrEmpty() -> true
    matchesHistoricalDefault -> false
    // K6.2.3.1：非空且不等于历史默认集的集合，只能来自用户自定义。
    else -> true
}
```

其余判定保持 K6.2.3 语义：

- `inferredDisabled` 只使用 `LEGACY_DEFAULT_ENABLED_PROVIDER_IDS`，不含 `jamendo`；
- `resolvedDisabled = userDisabledProviderIds ?: inferredDisabled`，新字段存在时优先；
- `providerSelectionUserControlled = providerSelectionUserControlled ?: inferredControlled`，新字段存在时优先；
- `toAppSettings()` 末尾仍统一调用 `sanitizeProviderSelection()`，确保 `enabled` 与 `userDisabled` 互斥。

因此修复只改变「DataStore 旧快照自定义集合」这一路推断，不放宽任何默认启用范围。

### 1.3 迁移矩阵（真实调用链）

测试直接调用 `PersistedSettingsV1.toAppSettings()` 与 `migrateProviderDefaults()`，未复制推断逻辑。

| 旧快照 enabled | 判定 | 迁移结果 |
|---|---|---|
| `null` | 未显式控制 | 当前默认集；不推断禁用 |
| `∅` | 显式关闭全部 | 保持空集；禁用名单为历史默认集（不含 Jamendo） |
| `{netease}` | 历史默认，未显式控制 | 补入 Jamendo |
| `{netease, qqmusic, bilibili}` | 历史默认，未显式控制 | 补入 Jamendo |
| `{netease, qqmusic, bilibili, modeb}` | 历史默认，未显式控制 | 补入 Jamendo |
| `{netease, qqmusic}` | 用户自定义 | 原样保留，**不补 Jamendo** |
| `{netease, bilibili}` | 用户自定义 | 原样保留，**不补 Jamendo** |

补充覆盖：

- 新旧字段同时存在时，以新字段为准，不再按旧集合重新推断覆盖；
- 写盘 → 读回 → 再次迁移后，用户选择不变；
- 冲突快照 `enabled ∩ userDisabled != ∅` 读回后自动清洗，且 Jamendo 不会被推断为用户禁用。

## 2. 任务 B：迁移测试补齐

文件：`shared/src/commonTest/kotlin/org/feeluown/mobile/ProviderSelectionIntentTest.kt`

新增/修正：

- `persistedSnapshotMigrationMatrixMatchesK6231()`：7 行矩阵，逐行检查 `userControlled`、
  启用集合、禁用名单、迁移结果与互斥性。
- `explicitNewFieldsOverrideLegacyInference()`：新旧字段并存时以新字段为权威。
- `customSetSurvivesWriteReloadAndMigrationUnchanged()`：写盘、读回、迁移、再次读回不改变自定义集合。
- `oldSnapshotCustomSetIsControlledAndNeverMarksJamendoDisabled()`：替换旧的错误期望；
  现在断言自定义集合不被迁移加入 Jamendo。

文件：`shared/src/commonTest/kotlin/org/feeluown/mobile/AppSettingsRepositoryTest.kt`

- 原 `upgradingUserGetsJamendoEnabledAutomaticallyOnce()` 改用历史默认集作为输入，保留「历史默认集升级补 Jamendo」覆盖。
- 新增 `customSnapshotNeverGetsJamendoAutomatically()`，通过真实 Repository 加载旧自定义快照，
  断言不补 Jamendo、禁用名单也不含 Jamendo。

## 3. 任务 C：分享链接真实调用链验收

### 3.1 真实调用链

测试文件：`shared/src/commonTest/kotlin/org/feeluown/mobile/SharedResourceActionChainTest.kt`

链路：

```text
port.open(分享文本)
  → parseSharedResource()
  → resolveAccess()（ProviderRegistry / AppSettings）
  → ALREADY_ENABLED / AUTO_ENABLE_ALLOWED / TEMPORARY_USE_REQUIRES_CONSENT
  → ProviderDetailOwners.track.open(...)
```

测试使用真实的 `createSharedResourceActionPort()` 创建 Controller；
`ProviderDetailOwners` 用可记录调用次数的测试替身，验证是否真的调到目标详情页 Owner。
这不是 Activity/Compose 真机测试，详见「未覆盖」小节。

### 3.2 覆盖结果

| 场景 | 断言 |
|---|---|
| 已启用音源 | 直接打开歌曲详情，不弹确认，不写运行期启用集合 |
| 用户从未关闭的来源 | 沿用原有自动启用链路，写一次持久化启用集合并触发配置变更 |
| 用户明确关闭的来源 | 先出现确认提示；确认前不打开、不写设置 |
| 用户同意 | 只打开一次；启用集合与禁用名单不变；重复确认不再打开 |
| 用户拒绝 | 不打开、提示保持关闭；拒绝后再次确认仍不打开 |
| 全部音源关闭 | 任意来源都先确认；临时打开后仍保持空集合，不恢复默认 |
| 打开失败 | 详情页 Owner 抛错时显示真实失败原因，不出现「未更改音源设置」的成功反馈 |
| App 重启 | 临时使用后写盘读回，用户原有关闭状态不变 |

### 3.3 失败反馈修复

文件：`shared/src/commonMain/kotlin/org/feeluown/mobile/app/SharedResourceActionController.kt`

`ShareProviderConsentGate.confirmTemporaryUse()` 之前直接调用 `onTemporaryOpen(resource)`，
若目标详情页打开失败，异常会向上抛，且不会显示任何失败反馈；调用方也不会收到成功/失败结果。
K6.2.3.1 改为：

```kotlin
val result = runCatching { onTemporaryOpen(resource) }
result
    .onSuccess { onFeedback("已临时打开「${resource.providerName}」，未更改音源设置") }
    .onFailure { throwable ->
        val message = throwable.providerFailureOrNull(resource.providerId)?.userMessage
            ?: throwable.message
            ?: "资源打开失败"
        onFeedback(message)
    }
```

同时 `pending` 在进入打开前先被清空，避免重复点击/重复确认造成二次打开。

### 3.4 未覆盖（不得写成真机验收）

- Android `MainActivity` 接收外部分享 Intent 的 Activity 级链路未跑真机。
- Compose 弹窗实际显示、点击热区、系统返回键关闭弹窗未做截图/真机验证。
- 网络加载、音频 HTTP 响应、解码与持续播放未执行；这不是 K6.2.3.1 的范围。

## 4. 任务 D：设置损坏恢复回归

保留 K6.2.3 的三级恢复策略，并补充/确认以下回归：

| 场景 | 结果 |
|---|---|
| 备份含用户自定义集合 | 从备份恢复，集合原样保留，写回一次带恢复记录的快照 |
| 备份损坏、旧设置存在 | 继续尝试旧设置并恢复成功，不直接保守重置 |
| 无备份、无旧设置 | 保守关闭全部音源，不写回默认集覆盖损坏快照 |
| 旧设置声明为空但无真实旧数据 | 不视为恢复成功，仍走保守重置 |
| 读取/恢复失败 | 保守设置 + 错误提示，不默认全开 |
| 用户显式关闭全部后备份恢复 | 保持空集合与禁用名单，不扩大启用范围 |
| 唯一损坏快照 | 原文先另存隔离键，主快照不被默认内容覆盖 |

相关测试：`AppSettingsRepositoryTest`、`SettingsPersistenceTest`。

## 5. 任务 E：13 个社区候选状态保持原样

本阶段未修改任何准入代码或候选记录；`provider:sourceupdate` 全量测试通过。

| 候选 | 状态 |
|---|---|
| 长青 | STATIC_BLOCKED |
| 星澜 | STATIC_BLOCKED |
| 元力菌 | SOURCE_NOT_FOUND |
| 念心 | SOURCE_NOT_FOUND |
| 全豆要 | STATIC_BLOCKED |
| LX-玉宁熙 | STATIC_BLOCKED |
| 墨澜音乐源 | SOURCE_NOT_FOUND |
| 星海音乐源 | SOURCE_NOT_FOUND |
| 溯音 | STATIC_BLOCKED |
| 音乐下载器 V6 | STATIC_NEEDS_REVIEW |
| 忆音 | STATIC_NEEDS_REVIEW |
| 统一音乐源 | SOURCE_NOT_FOUND |
| Fish-Music | STATIC_BLOCKED |

`DEFAULT_ELIGIBLE` 仍为 0，`defaultExecutableIds()` 仍恒为空。

## 6. 测试与编译

### 6.1 实跑测试

| 模块 / 任务 | 结果 |
|---|---:|
| `shared:desktopTest` | 89 类，449 用例，0 失败 |
| `persistence:settings:desktopTest` | 1 类，6 用例，0 失败 |
| `feature:providercatalog:desktopTest` | 1 类，5 用例，0 失败 |
| `androidApp:testDebugUnitTest` | 8 类，34 用例，0 失败 |
| `provider:sourceupdate:desktopTest` | 29 类，231 用例，0 失败 |
| `provider:lxruntime:desktopTest` | 14 类，136 用例，0 失败 |
| `provider:lxruntime:testAndroidHostTest` | 12 类，124 用例，0 失败 |
| **合计** | **154 类，985 用例，0 失败** |

### 6.2 编译

- `shared:compileAndroidMain`：通过。
- `androidApp:compileDebugKotlin`：通过。
- `shared:compileKotlinIosArm64`：通过。
- `shared:compileKotlinIosSimulatorArm64`：通过。
- `shared:compileTestKotlinIosArm64`：通过。
- `shared:compileTestKotlinIosSimulatorArm64`：通过。

### 6.3 未执行

- 当前 Windows 环境无 macOS，未执行 iOS framework link；上述 iOS 结果**仅为 klib 编译通过**。
- 未执行 Android 真机、家庭 Wi-Fi、中国大陆移动网络、真实播放与故障回退验收。
- 未运行任何第三方社区脚本。

## 7. 改动文件

- `shared/src/commonMain/kotlin/org/feeluown/mobile/app/AppSettingsRepository.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/app/SharedResourceActionController.kt`
- `shared/src/commonTest/kotlin/org/feeluown/mobile/ProviderSelectionIntentTest.kt`
- `shared/src/commonTest/kotlin/org/feeluown/mobile/AppSettingsRepositoryTest.kt`
- `shared/src/commonTest/kotlin/org/feeluown/mobile/SharedResourceActionChainTest.kt`（新增）
- `docs/k6-2-3-1-snapshot-migration-and-share-chain.zh-CN.md`（新增）
- `docs/README.md`

## 8. 提交与远端状态

- 代码/主体文档提交：`367d3730f02b8a7217089b1bbf6d87b5e8bc622d`
- 本地 HEAD：`367d3730f02b8a7217089b1bbf6d87b5e8bc622d`（SHA 回填提交前）
- 远端 `work/android-community-discovery` HEAD：`367d3730f02b8a7217089b1bbf6d87b5e8bc622d`（SHA 回填提交前）
- 远端 `master` HEAD：`fc05530c09966dedacb413168a1dc6fda0d3afe1`
- 工作区：干净；未修改、未推送 `master`

## 9. 边界声明

本阶段 PASS 仅表示旧快照迁移与分享链接用户意图边界得到修复和验证。
它不代表任何社区音源已通过来源取证、静态审查、Runtime 验证或真实播放验收，
也不代表社区音源可默认启用。K6.3 及后续阶段仍需独立完成。
