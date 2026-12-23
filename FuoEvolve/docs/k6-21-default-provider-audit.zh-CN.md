# K6.21 默认音源设置专项审计报告（K6.21-A2）

- 日期：2026-12-23
- 证据：`docs/evidence/k6-21/default-provider-inventory.json`、`17-19-discrepancy-audit.json`。
- 结论先行：**默认音源是 17 个，不是 19 个**；`publicweb-aggregate`（K6.20 三个 B 类上游）仅注册、默认不启用，符合准入纪律。

## 1. 各类数量一览

| 口径 | 数量 | 来源 |
|---|---:|---|
| 新安装默认启用 `DEFAULT_ENABLED_PROVIDER_IDS` | **17** | `AppSettingsContracts.kt:267`、`DefaultProviderConfigurationTest.kt:9` |
| 默认排序 `DEFAULT_PROVIDER_ORDER_IDS` | 21 | `AppSettingsContracts.kt:289` |
| 编译期注册 Factory（`ProviderComposition.factories`） | 27 | `ProviderComposition.kt` |
| 注册但默认关闭 | 10 | 27 − 17 |
| Android 内置 `assets/providers.json` `enabled` | 3（陈旧未读取） | `androidApp/src/main/assets/providers.json` |

## 2. 新安装用户真正启用的 17 个来源

`netease`、`qqmusic`、`bilibili`、`modeb`、`jamendo`、`changqing-independent`、`stellarwave-independent`、`yuanli-independent`、`changqing-fma`、`nianxin-scottbuckley`、`qdy-opengameart`、`changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`、`suyin-audiomusic`、`music-downloader-v6-legal`。

Android 内置 `providers.json` 的 `enabled`（`netease`/`qqmusic`/`bilibili`）为陈旧静态配置，未被 Kotlin 代码读取（`docs/release-candidate-checklist.zh-CN.md:70` 已记录），**不是**实际默认启用数量，不得据此宣称「Android 默认 3 源」。

## 3. A2 六问逐项回答

1. **新安装用户真正启用了多少个来源？** 17 个（见上）。
2. **哪些来源可以播放完整歌曲？** `jamendo` 及 11 个开放/独立替代来源（`changqing-independent` Audius、`stellarwave-independent` ccMixter、`yuanli-independent` open.audio、`changqing-fma` FMA、`nianxin-scottbuckley` Scott Buckley CC BY 4.0、`qdy-opengameart` OpenGameArt、`changqing-internetarchive` Internet Archive、`tongyi-wikimedia` Wikimedia Commons、`yuningxi-incompetech` Incompetech、`fish-music-openmusicarchive` Open Music Archive、`suyin-audiomusic`/`music-downloader-v6-legal` Internet Archive 公有领域馆藏）可完整播放其对应开放/独立曲库；`netease`/`qqmusic`/`bilibili`/`modeb` 的**现代中文商业流行真实可播放仍为 0**（K6.20 严格可核实口径延续），主要承担搜索与官方跳转。逐来源技术可播放证据见 `docs/k6-20-chinese-coverage.zh-CN.md` 及 `docs/evidence/k6-20/coverage-cases.csv`。
3. **哪些只支持搜索？** `netease`/`qqmusic`/`bilibili` 在缺乏可核实第三方完整播放能力时，产品上按 D 类辅助（搜索发现 + 官方跳转）对待；能力注册表 `SearchFeatureBindings.kt` 对聚合类保守声明 `canProvideHighQuality=false`、`canDownload=false`、`healthStatus=UNKNOWN`。
4. **哪些需要登录或用户自行配置？** `lxscript`（需用户导入 LX 脚本）、`ytmusic`（地区可达性与登录）、Subsonic/Navidrome（需用户自建服务地址与账号，默认关闭）、`jamendo`（内置默认 `client_id`，留空保存则停用）。
5. **哪些已经注册但默认关闭？** 10 个：`ytmusic`、`audiomack`、`lxscript`、`nianxin-preview`（30 秒试听，非完整曲目）、`yiyin-chinesepop`、`xinghai-historical`、`fish-music-openverse`、`stellarwave-aggregate`、`quandouya-aggregate`、`publicweb-aggregate`。
6. **用户显式关闭来源后，是否可能被迁移或更新重新启用？** 否。`migrateProviderDefaults(enabledProviderIds, fromVersion, userControlled, userDisabledProviderIds)` 在 `userControlled=true` 时只推进版本号不补入新默认源；分段补入时减去 `cleanDisabled`；结果中 `enabled` 与 `userDisabled` 互斥。K6.20 的聚合调度器同样对用户关闭的后端保持 `Disabled`、健康探测永不复活（见 `AggregateScheduler.kt`）。

## 4. `publicweb-aggregate` 专项审查

K6.20 新增的 3 个底层上游 `xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa` 公开使用条款均未核实，属 **B 类**。核查结论：
- `ProviderComposition.kt` 末尾注册 `PublicWebProviderFactory`，注释明确「仅注册不默认启用」；
- 不在 `DEFAULT_ENABLED_PROVIDER_IDS`，也不在 `DEFAULT_PROVIDER_ORDER_IDS`；
- `SearchFeatureBindings.kt` 保守声明 `canProvideHighQuality=false`、`canDownload=false`、`healthStatus=UNKNOWN`；
- **符合「不得未经审计直接默认启用」纪律，K6.21 不改动其默认状态。**

## 5. 17/19 配置差异勘误

详见 `docs/evidence/k6-21/17-19-discrepancy-audit.json` 与 `docs/k6-21-baseline-audit.zh-CN.md` 第 3 节。K6.20 报告中「19」为历史报告错误，实际为 17，差异为 K6.10 移除的 `yiyin-chinesepop`、`xinghai-historical`。不改历史报告、不改代码，以本勘误记录为准。

## 6. 阶段结论

默认配置与迁移机制 **PASS**（尊重用户关闭、不覆盖老用户、不静默开启 B 类、不通过重置制造默认可用）；历史报告计数勘误已闭环。
