# K6.13 专项 C：跨来源搜索结果合并与统一展示

> 代码：`core/model/.../CatalogSearchMerger.kt`、`CatalogPresentation.kt`、`shared/.../UnifiedCatalogSearchAdapter.kt`
> 测试：`CatalogSearchMergerTest.kt`（100 个样本）、`UnifiedCatalogSearchAdapterTest.kt`（10 个集成样本）

## 1. 合并流程

```
ProviderSearchRepository / LocalMusicRepository
        │  (既有 MusicTrack)
        ▼
CatalogTrackAdapter.fromMusicTrack / localTrack   ← SourceCapabilityRegistry 能力声明
        │  (CatalogTrackCandidate)
        ▼
CatalogSearchMerger.merge(query, candidates, enabledProviderIds)
        │  (CatalogSearchResult / MergedCatalogTrack)
        ▼
CatalogPresentationMapper.toViewState()            ← 普通用户卡片，默认隐藏 Provider 名称
```

组合层入口：`shared/.../SearchFeatureBindings.kt` 的 `createUnifiedCatalogSearchService(...)`。既有 `SearchFeature` 的泛型契约、搜索作用域与全关语义未被修改。

## 2. 合并规则

1. **来源过滤**：`providerId` 非空；若传入 `enabledProviderIds` 则必须包含该来源；来源需声明 `canSearch` / `canResolvePlayback` 或提供官方外链；可选排除仅外链候选。
2. **去重**：同一来源同一 trackId 只保留一次。
3. **分组**：按来源顺序（`providerOrder`）与 `trackId` 稳定排序后，逐个与已有分组锚点比较；仅当匹配为 `SAME_RECORDING` 或 `LIKELY_SAME_RECORDING` 时并入置信度最高的分组；否则新建分组。
4. **代表曲目**：优先取可播放候选；否则取排序最靠前的来源。标题/艺术家/专辑/封面使用代表来源的原始值。
5. **版本集合**：合并组内所有来源的版本标记并集；合并结果保留 `matchStatus` 与最小置信度。
6. **可播放判定**：`canResolvePlayback && canProvideFullTrack && healthStatus != UNAVAILABLE && rights.isPlayAllowed && isFullTrack`。试听、未授权、能力缺失来源不会成为 `bestPlayableSource`。
7. **本地曲目**：`trustTier = LOCAL_USER_SELECTED`；卡片 `isLocal = true`，本地完整文件显示“可播放（本地）”，不与在线播放自动切换。
8. **官方外链**：`officialExternalUrl` 仅用于展示“仅可查看官方来源”，不进入 App 内播放候选，不计入 `hasAuthorizedPlayback`。

## 3. 排序

合并结果排序优先级（`CatalogSearchMerger.mergedTrackComparator`）：

1. 标题匹配分（高者优先）；
2. 艺术家匹配分（高者优先）；
3. 版本匹配（查询带版本标记时匹配者优先）；
4. 是否有完整曲目；
5. 是否有授权可播放来源；
6. 最佳音质证据分（`qualitySortScore`，不是单纯码率）；
7. 来源健康状态；
8. 最小来源顺序；
9. `canonicalTrackId`（稳定兜底）。

## 4. 普通用户展示

`CatalogPresentationMapper`：

- 卡片字段：曲目、歌手、专辑、封面、是否可播放、状态文案、可选音质、版本选项、是否本地、是否仅官方外链；
- 状态文案：`可播放` / `可播放（本地）` / `仅可查看官方来源` / `仅试听，不是完整歌曲` / `暂不可播放`；
- 音质文案：`无损（已核验）` / `无损格式` / `高码率` / `标准音质` / `音质未知`；
- 默认 `providerDetails = null`，只有 `showProviderDetails = true` 才暴露 Provider ID 与来源曲目 ID；
- 版本选项按“录音室版优先 → 可播放优先 → 版本名称”排序，便于用户在同名不同版本间切换。

## 5. 统一搜索服务行为

`UnifiedCatalogSearchService`：

- 并行查询各已启用 Provider，单个来源异常/超时只记录到 `failedProviders`，不影响其他来源；
- 本地搜索失败同样隔离；
- 未注册能力声明的 Provider 使用保守声明（不可播放）；
- 空关键词返回“请输入关键词”；
- 部分来源失败且有结果时提示“（部分来源暂时不可用）”；全部失败且无结果时提示“搜索失败，请稍后重试”；
- 本地资产与合并结果做 `LocalOnlineMatcher` 匹配，结果带 `defaultSwitchToOnline = false`；
- 通过 `StateFlow<UnifiedCatalogSearchState>` 暴露状态，支持取消与代际丢弃过期结果。

## 6. 测试覆盖

- `CatalogSearchMergerTest`：100 个跨来源合并样本，覆盖同录音不同编码合并、原唱/翻唱分离、Live/Studio 版本选项、试听不冒充完整曲目、未授权不成为可播放候选、外链不伪装 App 内播放、隐藏 Provider 细节、禁用来源过滤、空状态与排序；
- `UnifiedCatalogSearchAdapterTest`：10 个集成样本，覆盖双来源合并与音质优先、翻唱分离、试听状态、未注册能力保守不可播放、关闭来源过滤、本地与在线合并及不自动切换、来源失败隔离、空查询、Provider 细节开关、仅外链卡片。

## 7. 局限与未完成

- 尚未替换现有 Compose 搜索结果页面，普通用户界面仍使用旧 `SearchFeature` 结果列表；
- 合并仅在单次查询内存中进行，未持久化 `CanonicalTrack` 与来源映射；
- 未接入真实 Provider 能力声明注册，实际 App 中需在组合根注册各 Provider 能力后才会显示可播放；
- 未实现跨查询的曲库缓存与增量更新。
