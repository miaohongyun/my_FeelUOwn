# K6.9 · 默认启用与配置迁移报告

## 1. 变更总览

| 项目 | K6.8 | K6.9 |
|---|---|---|
| 默认配置迁移版本 | v5 | **v6** |
| 新安装默认启用 Provider | 17 | **19** |
| 默认搜索顺序 Provider | 19 | **21** |
| 本阶段新增默认源 | `yiyin-chinesepop`、`xinghai-historical` | `suyin-audiomusic`、`music-downloader-v6-legal` |
| `defaultEligibleIds()` / `defaultExecutableIds()` | 空 | 空（不变） |

代码位置：`shared/src/commonMain/.../AppSettingsContracts.kt`。

## 2. v6 增量

```kotlin
const val CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 6

val PROVIDER_DEFAULTS_ADDED_IN_V6 = setOf(
    "suyin-audiomusic", "music-downloader-v6-legal",
)
```

默认启用集合新增：

- `suyin-audiomusic`：溯音替代，Internet Archive `audio_music` 公有领域馆藏；
- `music-downloader-v6-legal`：V6 合法下载，Internet Archive `opensource_audio` 公有领域逐曲下载。

默认顺序追加到既有默认源之后：

```text
... yiyin-chinesepop, xinghai-historical, suyin-audiomusic, music-downloader-v6-legal
```

`lxscript`、`ytmusic` 仍在默认顺序中但不默认启用（opt-in）；`fish-music-openverse` 仅注册不默认、不占默认顺序；`nianxin-preview` 仍仅试听不默认；墨澜不注册空壳、不加入默认。

## 3. 分段迁移规则

`migrateProviderDefaults` 按版本分段补入，不重放旧版本：

| 起始版本 | 补入集合 |
|---|---|
| v0 | v1 + v2 + v3 + v4 + v5 + v6 |
| v1 | v2 + v3 + v4 + v5 + v6 |
| v2 | v3 + v4 + v5 + v6 |
| v3 | v4 + v5 + v6 |
| v4 | v5 + v6 |
| v5 | v6 |
| v6 | 不补 |

## 4. 用户意图保护

- `userDisabledProviderIds` 中的来源在迁移中永不回补（包括本次 v6 两个新源）；
- 全部关闭状态（`enabledProviderIds` 为空且 `providerSelectionUserControlled=true`）升级后保持全关，不回退默认集；
- 用户自定义集合不被默认集合覆盖；旧快照非空且不等于历史默认集时判定为用户自定义；
- 历史默认集列表追加 v5 时代默认集（v0+v1+...+v5），用于旧快照意图判定；
- 分享链接临时打开不写入持久化启用集合；
- 新安装直接使用完整默认集（19 个），跳过迁移。

## 5. 测试

| 测试文件 | 覆盖 |
|---|---|
| `K69CommunityProviderRegistrationTest` | 生产注册、v6 常量、默认 19、顺序 21、V6 源在既有默认源之后、工厂互异、矩阵、证据边界 |
| `ProviderDefaultsMigrationTest` | v0..v5 分段迁移到 v6；v6 不再补；用户关闭 V6 源不回补；全关保持；自定义不覆盖 |
| `DefaultProviderConfigurationTest` | 默认集 19、顺序 21、v6 版本 |
| `K65ProviderDefaultsRepositoryTest` / `K66ProviderDefaultsRepositoryTest` | 仓库层迁移与版本同步 |
| `ProviderSelectionIntentTest` / `SearchProviderSelectionTest` | 搜索 Provider 选择与意图迁移 |
| `K66/K67/K68CommunityProviderRegistrationTest` | 历史阶段断言同步到 19/21/v6 |

全量 `allTests` 3,179 testcase 全部通过（0 失败 / 0 错误 / 0 跳过）。

## 6. Android / Desktop / iOS 一致性

默认配置与迁移逻辑位于 `shared/src/commonMain`，Android、Desktop、iOS 共用同一契约与迁移函数；本阶段未修改平台特有存储实现。iOS 仅完成 klib 与测试源码编译（未 link），未做真机/模拟器验证。

## 7. 结论

新增两个完整验收的 Provider 通过 v6 增量进入新安装默认集合；用户关闭、全关、自定义集合均受保护；空壳、未验收、历史 BLOCKED 脚本均未进入默认配置。13 目标中已完成 12 个，墨澜仍保留 `NOT_IMPLEMENTED`。
