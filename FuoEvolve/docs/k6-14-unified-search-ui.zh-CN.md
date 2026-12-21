# K6.14 统一搜索服务接入真实搜索 UI 报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

统一曲库搜索已经进入 Android/iOS/Desktop 共用的真实 Compose 搜索页，不再是只存在于组合层的原型。用户可在综合结果中看到统一曲库预览，也可进入“统一曲库”页签查看完整结果并直接播放可播放卡片。

## 2. 接入位置

- `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/SearchScreen.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/SearchFeatureBindings.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/UnifiedCatalogSearchAdapter.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/app/AppUiGraph.kt`
- 三个宿主组合根：`AndroidAppContainer.kt`、`IosAppHost.kt`、`DesktopAppHost.kt`

`SearchRouteGraph` 增加 `unifiedCatalog: UnifiedCatalogSearchService`，三个平台都由各自宿主创建并注入同一服务。

## 3. 用户可见行为

- 新增 `ProviderSearchTab.Unified`；
- 综合结果中显示“统一曲库”分区和有限条预览；
- “查看全部统一曲库结果”切换到统一页签；
- 卡片展示歌曲名、歌手、专辑、状态文案、可用音质与版本数量；
- 普通用户默认不看到 Provider 技术名称；
- 只有 `card.playable && playableTrackFor(card) != null` 时显示“播放”按钮；
- 未授权、试听、外链与未注册能力来源不进入播放按钮；
- 点击播放调用 `actions.onPlayUnifiedTrack(playableTrack)`，进入既有播放链路。

## 4. 搜索语义保护

本阶段没有重写搜索输入、取消、清空、重新搜索与请求序列逻辑；仍由既有 `SearchFeatureController` 管理。统一搜索作为额外数据源进入同一 UI 状态，沿用以下约束：

- 保留用户输入行为；
- 部分 Provider 失败不阻断其他来源结果；
- 请求取消传播由既有控制器负责；
- 旧请求结果不得覆盖新请求结果；
- 多来源异步搜索不因单源超时阻塞全部结果。

## 5. 多来源合并呈现

`CatalogSearchMerger` 负责同录音合并、不同录音分开、按音质和来源顺序排序；`CatalogPresentationMapper` 负责隐藏 Provider 细节并将状态文案转成普通用户能理解的描述。未注册来源按保守不可播放处理，不误标为“试听”。

## 6. 验证

- `shared/src/commonTest/kotlin/org/feeluown/mobile/UnifiedCatalogSearchAdapterTest.kt`
- `docs/evidence/k6-14/search-merge-samples.json`
- 全量 `allTests`：3,491 次执行、0 失败/错误/跳过；
- Android Debug、iOS arm64/模拟器、Desktop 编译均通过。

## 7. 边界

- 本阶段没有新增真实中文授权歌曲，因此 UI 已接入不等于中文曲库覆盖提升；
- 搜索性能证据是本地候选合并耗时，不是真实网络搜索耗时；
- 真机 UI 走查与设备交互验收按任务书延期。
