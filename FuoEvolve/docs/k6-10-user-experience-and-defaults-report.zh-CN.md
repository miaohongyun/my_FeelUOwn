# K6.10 · 默认配置与用户体验报告

## 1. 默认配置

| 项 | K6.9 | K6.10 |
|---|---|---|
| 新安装默认启用 | 19 | 17（移除 `yiyin-chinesepop`、`xinghai-historical`） |
| 默认顺序 | 21 | 21（两个来源保留顺序，便于用户显式开启） |
| 迁移版本 | 6 | 6（不新增默认源，保留 v6 迁移基线） |
| v1..v6 新增集合 | 固定 | 完全不变 |

移除理由：K6.10 权利准入下这两个来源真实可播放为 0，新安装默认启用会让普通用户搜索到空结果并多发起无效请求；目标与 Provider 不删除。

## 2. 迁移与用户意图

`migrateProviderDefaults()` 保持分段语义：

- 未显式控制的用户按 `fromVersion` 逐段补入 v1..v6 新增源；
- 用户显式关闭的来源不回补（`cleanDisabled`）；
- 显式关闭全部来源（`providerSelectionUserControlled && enabledProviderIds.isEmpty()`）在全关状态下保持全关，播放/下载/搜索路径都不回退默认集；
- 用户自定义非空集合只推进版本号，不覆盖；
- v6 老用户已经启用的忆音/星海不会被自动关闭。

新增 K6.10 测试：`k610V6UserKeepsPreviouslyEnabledZeroPlayableSources()`、`k610AllDisabledAndCustomUsersAreNeverReEnabledByMigration()`、`K610CommunityProviderRegistrationTest.v6MigrationBaselineIsPreserved...`。

## 3. 默认搜索优先级

`DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS = {yiyin-chinesepop, xinghai-historical}`：

- `AppSettings.searchProviderIdsForFeature()` 在用户没有显式指定 `searchProviderIds` 时，稳定排序把零可播放来源移到末尾；
- 老用户已启用它们时仍参与搜索，但不占前列；
- 用户在设置里显式指定搜索来源时尊重其顺序，不擅自重排；
- 全部来源关闭时搜索来源为空，不回退；
- 搜索聚合仍使用 `supervisorScope + async`，单个来源失败不影响其它来源；降权不额外增加串行等待。

## 4. 搜索失败与权利隔离呈现

- 网络故障：`ProviderFailureKind.Network` → 「网络请求失败，请检查网络后重试」；
- 限流：`RateLimited` → 「音源请求过于频繁，请稍后重试」；
- 无结果：真实指标记录 `NO_RESULTS` / `NO_VERIFIED_PLAYBACK`，不伪造曲目；
- 权利隔离：`RIGHTS_UNVERIFIED` / `RECORDING_PD_WORK_UNVERIFIED` 条目不进入普通播放结果，并在报告中记录证据来源与核验状态；
- 上游接口变化：`UpstreamContractChanged` → 「音源接口响应已变化，请更新应用或稍后重试」；
- 版权不可用：`CopyrightUnavailable` → 「该内容因版权或资源限制不可用」。

这些状态由 `ProviderFailurePresentation.userMessage`、`ProviderFailureMapping`、`ProviderResultFailureCompatibility` 与社区 Provider 映射统一输出，避免把限流写成“无结果”、把权利隔离写成“网络故障”。

## 5. 来源、作者与许可展示

- 搜索与详情保留 Provider ID / 名称、来源身份、作者、许可类型与许可 URL；开放曲库标为「开放曲库」，不与商业原版混淆。
- IA 条目使用 `RightsEvidence` 填写作者、权利人、上传者、原始权利声明、许可/公有领域依据、核验状态与时间；下载文件旁 `.meta.json` 另保存许可与证据字段。
- 30 秒试听（`nianxin-preview`）独立且不默认启用，不显示为完整歌曲；下载许可 UNKNOWN 一律拒绝，不把播放许可显示为可下载。

## 6. 播放失败切换

`CrossProviderPlaybackFailover`、`PlaybackStartCoordinator` 与 `KotlinProviderRepository` 的出入口保持：单个 Provider 解析失败后按已启用的其它来源继续尝试；IA 来源的播放地址在应用层出口重新做受控 GET 校验，失败视为该来源解析失败，不绕过安全边界。

## 7. 测试

- `DefaultProviderConfigurationTest`：新安装 17 默认 / 21 顺序，零可播放来源不在默认集但保留顺序；
- `SearchProviderSelectionTest`：降权顺序、显式选择、全关、关闭来源不参与搜索；
- `ProviderDefaultsMigrationTest` / `K66ProviderDefaultsRepositoryTest`：v6 基线、关闭/全关/自定义语义；
- `K610CommunityProviderRegistrationTest`：13 目标、PARTIAL 状态、默认集与注册一致。

## 8. 边界

未做设备端 UI 走查、真机播放与中国大陆网络验收；本报告中的用户体验结论均来自代码、单元测试与桌面真实网络证据。
