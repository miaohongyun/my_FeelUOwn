# K6.21-C 普通用户零配置搜索与播放体验审计

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；基线 HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）。
- 性质：**只做审计与报告，未修改任何生产代码，未修改历史报告，未 commit/push。**
- 唯一终极评价标准：普通中国大陆家庭用户安装后能否直接搜索中文歌曲并稳定听到完整、合法授权的歌曲。
- 配套结构化证据：`docs/evidence/k6-21/zero-config-scenarios.json`。
- 基线阅读：`docs/k6-20-overview.zh-CN.md`、`docs/k6-20-official-platform-fallback.zh-CN.md`、`docs/k6-20-chinese-coverage.zh-CN.md`、`docs/evidence/k6-20/automated-regression-summary.txt`；`docs/k6-20-zero` 不存在，已按约定跳过。

## 0. 三条不可混淆的界线

1. **搜索成功 ≠ 完整播放成功**：200 条实测搜索请求 200/200、严格身份命中 179/200，但完整可播放为 176/200，且另有 21 首无严格身份命中。
2. **技术完整可播放 ≠ 合法授权**：K6.20 的 5 个可实际取流上游全部为 B 类（`ThirdPartyPublicUnverified`，无公开条款），A 类为 0、默认启用为 0。
3. **代码/桌面探测 ≠ 新安装零配置真机体验**：176/200 来自桌面经本地代理、显式开启 5 个 B 类上游的探测脚本；新安装默认启用集合并不包含这些上游，且无 Android 真机与中国大陆直连出声验证（见 `docs/k6-21-android-mainland-acceptance.zh-CN.md`）。

## 1. 代码事实审计

### 1.1 默认启用集合与注册组合

| 事实 | 代码位置 | 结论 |
|---|---|---|
| `DEFAULT_ENABLED_PROVIDER_IDS` | `shared/src/commonMain/kotlin/org/feeluown/mobile/core/model/AppSettingsContracts.kt:267` | **17 个**：`netease`、`qqmusic`、`bilibili`、`modeb`、`jamendo`、以及 12 个开放/独立曲库替代源（`changqing-*`、`stellarwave-independent`、`yuanli-independent`、`nianxin-scottbuckley`、`qdy-opengameart`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`、`suyin-audiomusic`、`music-downloader-v6-legal`）。K6.20 报告中的「19」为历史报告错误，此处按代码事实 17 表述（勘误另见 `docs/evidence/k6-21/17-19-discrepancy-audit.json`，不改历史报告与代码）。 |
| `DEFAULT_PROVIDER_ORDER_IDS` | `AppSettingsContracts.kt:289` | **21 个**，含 4 个不在默认启用集但保留顺序的 ID：`lxscript`、`ytmusic`、`yiyin-chinesepop`、`xinghai-historical`。 |
| 生产组合根 | `shared/src/commonMain/kotlin/org/feeluown/mobile/ProviderComposition.kt:57`、`92` | 27 个工厂注册；末尾 `PublicWebProviderFactory`（`ProviderComposition.kt:135`）仅注册、不在默认启用与默认顺序；注释明确「公开条款未核实 → B 类，仅注册不默认启用」。K6.19 的 `StellarWaveProviderFactory`、`QuandouyaProviderFactory` 同样仅注册不默认启用。 |
| 能力注册表 | `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/SearchFeatureBindings.kt:70` | 对默认 17 个来源统一声明 `canSearch/canProvideMetadata/canResolvePlayback/canProvideFullTrack/canProvideLicenseInfo = true`、`healthStatus = HEALTHY`；这是**静态能力声明**，不是逐曲现代中文商业流行真实可播的证据。对 `publicweb-aggregate`（第 125 行）、`stellarwave-aggregate`、`quandouya-aggregate` 声明 `canProvideLicenseInfo = false`、`canProvideHighQuality = false`、`healthStatus = UNKNOWN`，保守处理正确。 |

### 1.2 搜索与展示链路

- `SearchFeatureBindings.kt:31` 的 `createSearchFeatureController` 通过 `providerRepository.searchAll(keyword, providerId)` 执行搜索，并接入 `createProductionSourceCapabilityRegistry()` 驱动的统一曲库服务（第 145 行）。
- `SearchScreen.kt:114-125` 的 `performSearch` 同时提交 `SearchAction.Submit` 与 `actions.onUnifiedSearch(normalized)`，即「综合/全部歌曲」与旧搜索双轨并行。
- `CatalogPresentationMapper.toCards`（`core/model/src/commonMain/kotlin/org/feeluown/mobile/CatalogPresentation.kt:72`）依据 `track.hasAuthorizedPlayback || localPlayable` 计算 `playable`；不可播时状态文案为「暂时没有可用播放来源」（第 109 行），试听为「仅试听，不是完整歌曲」，有官方来源为「仅可查看官方来源」，并生成 `officialFallbackUrl`（第 88-96 行）。

## 2. 零配置场景逐项评估（任务 C2）

场景口径严格分开：

- **口径 A（新安装零配置默认 17 个来源）**：不导入脚本、不配置参数、不手动开启开关。
- **口径 B（K6.20 200 条实测）**：桌面经本地代理、显式开启 5 个 B 类上游（`gdstudio-api-php`、`vkeys-api`、`xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`）的逐曲真实流探测，证据为 `docs/evidence/k6-20/coverage-cases.csv`。

| 场景（查询） | 200 条实测严格样本与完整可播（口径 B） | 口径 A：搜索 / 身份 / 完整音频 / 合法条件 / 自动切源 / 自动歌词 / 收藏 |
|---|---|---|
| 周杰伦 | 10/10 完整可播（E1-002…E1-009、E1-042、E1-103）；均含 vkeys，2 条含 gdstudio | 搜索：部分可确认（默认含 netease/qqmusic/bilibili 公开搜索，逐条实测 NOT_RUN）；身份：NOT_RUN；完整音频：**基线判定 0**（默认 17 来源下现代中文流行真实可播放仍为 0），真机出声 NOT_RUN；合法条件：**不具备**；自动切源：代码有 `CrossProviderPlaybackFailover`/`AggregateScheduler`，但默认无有效可播候选，NOT_RUN；自动歌词：NOT_RUN；收藏：NOT_RUN |
| 陈奕迅 | 8/8 完整可播（E1-010…E1-014、E1-043、E1-111、E2-005） | 同上：完整音频基线判定 0、合法条件不具备，其余逐条 NOT_RUN |
| 邓紫棋 | 4/4 完整可播（E1-040、E2-002/003/004）；1 首仅新增上游可播 | 同上 |
| 林俊杰 | 4/4 完整可播（E1-037/038/041、E2-068）；1 首仅新增上游可播 | 同上 |
| 五月天 | 5/5 完整可播（E1-035/036/062/070、E2-073） | 同上 |
| 朴树 | 3/3 完整可播（E1-001、E1-045、E1-102）；E1-001 有 5 个独立完整上游 | 同上 |
| 毛不易 | 4/4 完整可播（E1-022/023/047、E2-065）；2 首仅新增上游可播 | 同上 |
| 近期热门中文歌曲（现代中文流行 54 条） | 严格身份命中 53/54（98.1%），完整可播 52/54（96.3%）；不可完整播放 E2-024、E2-056 | 搜索：部分可确认；身份：NOT_RUN；完整音频：**基线判定 0**；合法条件：**不具备**（A 类 0、默认启用 0）；自动切源/歌词/收藏：NOT_RUN |

**逐项诚实结论**：

1. **搜索是否成功**：代码层与公开搜索探测显示默认来源可发起搜索（K6.20 四平台搜索请求 200/200），但「新安装默认配置下逐曲检索并严格身份命中」本轮无真机/默认配置实测，标记 `NOT_RUN / 无法从现有证据确认`。
2. **身份是否正确**：口径 B 有严格身份命中证据（目标 7 位歌手共 38 条严格样本、全部命中）；口径 A 无逐条实测，标记 `无法从现有证据确认 / NOT_RUN`。歌手名单独查询（如 E1-088「周杰伦」、E1-095「陈奕迅」）在严格身份口径下不计命中。
3. **是否获得完整音频**：口径 B 目标样本 38/38 完整可播（STREAM_VERIFIED，非试听，非真机出声）；**口径 A 依据 K6.19/K6.20 基线结论，默认 17 来源下现代中文流行真实可播放仍为 0**：`netease` 的 `resolve()`（`provider/netease/src/commonMain/kotlin/org/feeluown/mobile/provider/netease/NeteaseProvider.kt:127`）走 `weapi/song/enhance/player/url`，无登录/会员凭据时 `url` 为 null 或试听；`qqmusic`、`bilibili` 同受平台能力限制；而真正能取流的 5 个 B 类上游分属 `publicweb-aggregate`、`stellarwave-aggregate`、`quandouya-aggregate`，全部默认不启用。因此新安装用户对上述商业中文流行**默认拿不到完整音频**；本轮真机出声为 `NOT_RUN`。
4. **是否具备合法使用条件**：**否**。5 个可实际取流上游均为 B 类无公开条款，A 类 0、默认启用 0。默认开放曲库来源（Jamendo、Internet Archive、Wikimedia、ccMixter、FMA、Incompetech 等）可合法播放其对应开放/独立曲库，但曲库内容不是周杰伦等现代中文商业流行。
5. **能否自动切源**：工程已实现 `CrossProviderPlaybackFailover`、`AggregateScheduler`（7 态健康机、429 冷却、half-open、`upstreamKey` 去重、用户关闭不复活），口径 B 中 170/200（85.0%）具备 ≥2 条独立完整线路、107/109 首出现上游失败后最终完整可播；但**口径 A 默认无有效可播候选**，无法「自动切到能播的源」，且默认配置切源实测 `NOT_RUN`。
6. **能否自动匹配歌词**：代码存在 `lyricsAssociations` 持久化（`AppSettingsContracts.kt:119`、`PlaybackFeatureBinding.kt:224`）及各 Provider `lyrics()`（如 `NeteaseProvider.kt:191`），但「新安装用户搜索→播放→自动匹配歌词」链路无逐条实测 → `无法从现有证据确认 / NOT_RUN`。
7. **能否收藏**：UI 收藏入口与 `FavoriteCatalog`（`shared/src/commonMain/kotlin/org/feeluown/mobile/feature/home/FavoriteCatalog.kt`）存在，搜索页有 `onAddToPlaylist` 回调（`SearchScreen.kt:77`）；但对目标歌曲的收藏成功与否依赖可播放卡片与用户操作，本轮无实测 → `无法从现有证据确认 / NOT_RUN`。

> **零配置现状结论**：普通中国大陆用户新安装后，**搜得到候选但不能稳定听到完整、合法授权的周杰伦等现代中文流行**。K6.20 的 176/200 是开启 B 类上游后的技术能力上限，不是零配置默认体验；搜索成功、技术完整可播与合法授权三者不能互相替代。

## 3. 默认来源策略审查（任务 C3-策略）

| 审查项 | 代码事实 | 结论 |
|---|---|---|
| 只有 A 类审计通过才进默认启用候选 | `AppSettingsContracts.kt:267-288` 默认 17 个中不含 `publicweb-aggregate`、`stellarwave-aggregate`、`quandouya-aggregate`、`yiyin-chinesepop`、`xinghai-historical`（K6.10 因真实可播放 0 移除）；`ProviderComposition.kt:133-135` 明确 K6.20 三上游 B 类仅注册 | **PASS**：未把 B 类写入默认启用集；A 类 0 个，因此没有新增默认候选 |
| 尊重用户关闭状态 | `AppSettingsContracts.kt:559-563` `isProviderDisabledByUser`；`migrateProviderDefaults` 用 `cleanDisabled` 减去 `userDisabledProviderIds`（第 431、448-465 行）；`sanitizeProviderSelection` 保证 enabled 与 disabled 互斥（第 544 行） | **PASS**：用户显式关闭的来源不会被自动化路径（脚本安装、目录刷新、迁移）静默复活 |
| 不覆盖老用户配置 | `migrateProviderDefaults` 在 `userControlled == true` 时只推进版本号、不补入新默认源（第 437-443 行）；`legacyProviderSelectionFrom` 区分缺键/历史默认集/空集/自定义（第 505-536 行）；`conservativeRecoverySettings` 在设置损坏且无备份时不启用任何音源并提示用户（第 574-582 行） | **PASS**：不覆盖老用户配置，不使用保守重置制造「默认可用」 |
| 不静默开启 B 类 | `PublicWebProviderFactory` 不在 `DEFAULT_ENABLED_PROVIDER_IDS` 与 `DEFAULT_PROVIDER_ORDER_IDS`；K6.20 未新增默认迁移版本（仍为 `CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 6`，第 306 行） | **PASS**：未通过迁移或静默路径开启 B 类 |
| 不通过重置配置制造默认可用 | 设置恢复优先级为备份 > 旧版本 > 保守重置，`RESET_CONSERVATIVE` 明确「不启用任何音源」并给出用户提示（第 193-207、574-582 行） | **PASS** |
| 新安装与旧安装迁移行为 | 新安装取 `DEFAULT_ENABLED_PROVIDER_IDS`（17）；旧安装按 `providerDefaultsMigrationVersion` 分段 v1..v6 补入、一次且幂等；显式控制/显式关闭者不补；老用户已启用的零可播放源（yiyin/xinghai）不被自动关闭 | **PASS（策略层面）**；单元测试覆盖见 `DefaultProviderConfigurationTest`、`ProviderDefaultsMigrationTest`、`K610CommunityProviderRegistrationTest`（引自 K6.10 报告第 7 节） |

**策略结论**：默认来源策略的工程约束**合规且保守**，问题不在策略失守，而在**缺少 A 类合法中文现代流行来源可供进入默认集**。任何为提升零配置体验而直接把 B 类上游加入默认集的做法，都会违反「合法使用条件」这一终极标准，不应采纳。

## 4. 官方平台兜底审查（C3）

### 4.1 已实现

- `OfficialPlatformLinks.kt`（`core/model/src/commonMain/kotlin/org/feeluown/mobile/OfficialPlatformLinks.kt:50`）支持 9 个平台（含网易云、QQ 音乐、酷我、酷狗、咪咕），提供 `search(platform, query)` 官方搜索页、`detail(platform, rawId)` 公开分享页（ID 正则校验 `NUMERIC_ID`/`SONG_MID`/`FILE_HASH`/`BV_ID`）、`fallbackForTrack`（优先所属平台分享页，否则退回官方搜索页，未知平台默认网易云搜索）、`validateOfficialUrl`（仅 HTTPS + 9 平台主机白名单 + 禁止 userinfo/空白）、`openMode`（Android → `ANDROID_APP_OR_BROWSER`）。不生成 App Scheme、不携带 Cookie/Token。
- `CatalogPresentationMapper.toCards`（`CatalogPresentation.kt:88-96、124`）为不可播且无 `officialExternalUrl` 的卡片生成 `officialFallbackUrl`。
- `SearchScreen.CatalogTrackRow`（`SearchScreen.kt:832-843`）在不可播时显示「在官方音乐平台打开」文本按钮，`onClick = { runCatching { uriHandler.openUri(officialUrl) } }` 由用户主动点击触发；**无 `LaunchedEffect`/自动跳转**，不改变 `playable`、不写播放记录、不计入播放成功率。
- 单元测试 `OfficialPlatformLinksTest` +3、`UnifiedCatalogSearchAdapterTest`（引自 K6.20 报告第 3 节）覆盖链接生成、主机白名单与编码。

### 4.2 缺口（与 K6.20 报告一致，本轮核实仍存在）

1. **无严格身份命中时缺少全局「去官方平台搜索」入口**：`SearchScreen.kt:990-997` 的 `EmptySearchHint` 仅显示标题「输入关键词查找音乐」或「没有结果」；整个 `SearchScreen.kt` 中不存在平台选择（网易云/QQ/酷我/酷狗/咪咕）或「去官方平台搜索」按钮。`OfficialPlatformLinks.search` API 虽已具备逐平台官方搜索链接能力，但**未在「无结果」界面接入**。200 条中 21 首无严格身份命中查询因此拿不到逐曲「在官方音乐平台打开」按钮，也没有全局搜索出口。
2. **未做真机点击打开验证**：`UriHandler.openUri` 在 Android 上拉起官方 App/网页的实际行为未在真机验证（Android 真机缺失，见 D 报告）。
3. **默认兜底平台单一**：`fallbackForTrack` 在平台未知时默认网易云搜索，不提供用户主动选择 5 个中文官方平台的交互。
4. **统计口径正确**：官方跳转不计入 App 内完整播放成功率（K6.20 口径 176/200，24 首兜底单列）；符合「不伪造卡片、不自动跳转、不计入播放成功」要求。

## 5. C4 用户界面技术细节暴露审查

| 检查项 | 代码事实 | 普通用户是否可见 |
|---|---|---|
| `upstreamKey` / `providerDetails` | `CatalogPresentation.kt:37-38、126-133`：`providerDetails` 仅在 `showProviderDetails == true` 时生成，内容为 `providerId:source.trackId(providerName)`；`SearchScreen.kt:881-887` 仅在 `card.showProviderDetails` 时显示「来源：…」 | **否**（默认 `false`；全仓生产代码调用 `CatalogPresentationMapper.toViewState` / `UnifiedCatalogSearchAdapter` 均未传 `true`，仅单元测试使用） |
| API 地址、HTTP 状态码、A/B/C 分类 | 搜索/展示链路无此类字段；失败文案在 `UnifiedCatalogSearchAdapter.kt:348-357` 收敛为「搜索失败，请稍后重试」「（部分来源暂时不可用）」；K6.10 报告第 4 节的错误映射也均为用户友好文案 | **否** |
| 技术性音源诊断 | 搜索页不展示诊断轨迹；`statusText` 为「可播放」「可播放（本地）」「仅试听，不是完整歌曲」「仅可查看官方来源」「暂时没有可用播放来源」；`availableQualities` 显示「无损（已核验）/无损格式/高码率/标准音质/音质未知」 | **否**（质量分级属用户可理解信息，非技术诊断） |
| 来源名称 | `SearchScreen.kt:1018-1032` `SearchProviderChip` 展示 `provider.providerName`（来源中文名），窄屏可横向滚动；设置页可见 Provider ID/许可信息（K6.10 报告第 5 节） | 来源中文名在搜索页可见，属产品化名称而非 `upstreamKey`/API/状态码；设置页由用户主动进入 |

**C4 结论**：普通用户在搜索/播放主流程**不会看到** `upstreamKey`、API 地址、HTTP 状态码、A/B/C 分类或技术性音源诊断；`showProviderDetails` 排障开关默认关闭且生产 UI 未启用，隔离有效。可改进项（仅建议，不改代码）：为「无结果」界面补充用户主动选择的官方平台搜索入口，避免普通用户面对「没有结果」时无合法出口。

## 6. 总结与建议（仅报告）

| 维度 | 结论 |
|---|---|
| 零配置搜索与播放 | **NO-GO**：默认 17 来源下现代中文商业流行真实可播放为 0（K6.19/K6.20 基线延续），无合法授权中文现代流行来源；本轮真机/大陆直连实测 NOT_RUN |
| 默认来源策略 | **PASS**：A 类门槛、用户关闭状态、老用户迁移、不静默开启 B 类、不重置制造默认可用均符合约束 |
| C3 官方平台兜底 | **PARTIAL**：有卡片不可播时「在官方音乐平台打开」已实现且统计口径正确；缺「无严格身份命中」时的全局「去官方平台搜索」入口与真机点击验证 |
| C4 用户界面 | **PASS**：普通用户不可见技术性字段与诊断；建议补充官方平台主动选择入口 |

**解除 NO-GO 的根本前提**：获得公开使用条件明确（A 类）的现代中文流行合法授权来源并默认启用；在具备 Android 真机、中国大陆家庭 Wi-Fi/移动数据直连与独立听音人员的环境补跑真机验收；补齐无严格身份命中场景的官方平台搜索出口。
