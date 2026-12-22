# K6.16 搜索历史与页面状态恢复

## 1. 审计结论

两套搜索服务（`SearchFeatureOwner` 与 `UnifiedCatalogSearchService`）均已有 `generation + searchJob.cancel()` 防旧请求覆盖新请求；`clear()` 会递增 generation 并清空结果。本阶段重点是历史规则可测试化、滚动位置保持与加载/空态叠加。

## 2. 修复与改进

- 新增 `SearchHistoryPolicy`：记录/规范化/去重/上限/删除统一收口，连续快速输入不写历史，只有提交搜索才记录；同一关键词忽略大小写去重，历史重搜只置顶已有项，不产生重复条目；上限 20 条；损坏 JSON 静默返回空，不崩溃。
- `SearchScreen` 两处结果列表改用 `rememberSaveable(LazyListState.Saver)`，进入详情/播放页返回后滚动位置保持；关闭搜索由 `SearchRoute.onBack` 统一调用 `unifiedCatalog.clear()`，不会再显示旧结果。
- 统一结果页加载中不再叠加空状态提示；综合页在任一搜索服务仍加载时也不显示空态。
- `clearCancelsPendingSearchAndDoesNotShowStaleResult` 测试：挂起请求期间调用 `clear()`，释放请求后确认结果、卡片、播放队列仍为空。

## 3. 测试证据

- `SearchHistoryPolicyTest`（9 项）：空白词不写、大小写去重、重搜置顶、上限、删除、损坏 JSON、解码规范化、编解码往返、normalize。
- `UnifiedCatalogSearchAdapterTest`（18 项，含新增竞态测试）：关闭搜索后旧请求不回填、范围/来源过滤、关闭来源不入请求、本地歌曲不切在线、播放队列上下文。

日志：`docs/evidence/k6-16/all-tests.log`。

## 4. 未做/边界

- 搜索结果增量加载/分页尚未实现，本阶段保持一次性结果。
- `showProviderDetails` 调试开关未接入统一搜索 UI；普通用户默认不展示 Provider 细节，符合 K6.15 约定。
- 未做真机返回键与进程重建后的滚动位置实测；K6.18 真机专项覆盖。
