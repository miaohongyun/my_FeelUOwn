# K6.15 统一搜索与播放链路

## 1. 统一搜索

- 生产入口：`AndroidAppContainer.createUnifiedCatalogSearchService()` 把 `searchController.uiState` 的 `searchScope` 与 `selectedSearchProviderId` 传给统一搜索服务。
- 请求前过滤：`SearchScope.Local` 只搜本地；`SearchScope.Provider` 只搜选中来源；`SearchScope.All` 搜启用集合。用户关闭的来源不发起请求。
- 用户全关：`enabledProviderIds` 为空集时只搜本地库，不回退默认集。
- 失败隔离：每个来源的 `async` 返回 `(providerId, tracks?)`，失败来源在主协程汇总为 `failedProviders`，不再并发写普通列表。
- 结果展示：`CatalogPresentationMapper` 默认不展示 Provider 内部字段；状态文案为“可播放 / 可播放（本地）/ 仅试听，不是完整歌曲 / 暂不可播放 / 仅可查看官方来源”。
- 本地歌曲修复：本地资产的 `rights.isPlayAllowed` 为 false（NOT_APPLICABLE），原解析逻辑导致卡片显示可播放但按钮拿不到来源；现在优先选 `LOCAL_USER_SELECTED` 且完整的来源，避免本地歌曲被自动切到在线来源。

## 2. 播放队列上下文

- 统一结果卡片点击“播放”时，以全部可播放卡片对应的真实 `MusicTrack` 建立队列，从所点卡片下标开始播放；上下文 `sourceId = unified-catalog`、`title` 为搜索词、`subtitle = 统一曲库`。
- `SearchAppPort.playUnifiedTracks()` 有默认实现，旧调用方仍可用单曲 `playUnifiedTrack()`。
- 关闭搜索时清理统一结果，避免返回搜索页展示过期卡片；Android/iOS/Desktop 三个组合根已接线。

## 3. 候选上限与 K6.14 不一致修正

- `playback/api` 新增公共常量 `PLAYBACK_MAX_CANDIDATES = 8`。
- `UnifiedPlaybackRouter.maxCandidates` 与 `CrossProviderPlaybackFailover.maxCandidates` 默认值都使用该常量。
- K6.14 报告中“最多尝试 8 个不同候选”与当时代码实际值 6 不一致；K6.15 已统一为 8，并新增测试 `defaultCandidateBoundMatchesUnifiedRouterConstant` 断言实际值。

## 4. 统一路由与原播放链职责边界

| 规则 | 负责方 | 生产状态 |
| --- | --- | --- |
| 来源启用/用户全关 | 统一搜索请求过滤；播放侧 `PlaybackFeatureOwner` 与 `PlaybackSmartReplacementPolicy.allowedProviderIds()` | 生产生效，空集不回退 |
| 录音身份、同名不同录音拒绝 | `isReplacementCompatible()`、`RecordingIdentityMatcher`、`sortReplacementScoreTies()` | 生产生效；候选失败不会切到同名不同录音 |
| 完整曲目/试听区分 | `SourceCapabilityDeclaration.canProvideFullTrack` 与 `CatalogTrackAdapter` | 生产生效；试听不会被当作完整歌曲 |
| 重复来源合并、音质排序 | `CatalogSearchMerger`、`UnifiedPlaybackRoutePlanner` 预排序 | 生产生效，预排序后 failover 不重复搜索 |
| rights/license 准入 | 原播放链 `evaluatePlaybackPermission()`、播放器 resolver | 生产生效；统一路由不重复判断 |
| 健康冷却、登录/会员/区域、地址失效重解析、取消传播 | 原播放链 `ProviderHealthTracker`、`resolvePlayback`、`FuoPlaybackService` | 生产生效；统一路由不重复判断 |
| 统一路由四项强制门禁 | `UnifiedPlaybackRoutePlanner` 诊断用 | 生产仍关闭，保持 K6.14 状态，不冒充独立门禁 |

## 5. 测试证据

- `UnifiedCatalogSearchAdapterTest`：搜索范围、关闭来源、失败隔离、同录音合并、翻唱不合并、试听非完整、本地可播放解析、队列顺序。
- `CrossProviderPlaybackFailoverTest`：候选上限与统一常量一致。
- `AppFeaturePortAdaptersTest`：统一播放队列、下标与上下文。
- `UserFacingErrorMessagesTest`：异常脱敏。
- 测试日志见 `docs/evidence/k6-15/all-tests.log` 与 `android-unit-tests.log`。
