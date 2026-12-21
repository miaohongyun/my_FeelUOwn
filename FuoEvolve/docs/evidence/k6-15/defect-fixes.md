# K6.15 缺陷修复记录

| # | 缺陷 | 证据/触发 | 修复 | 回归测试 |
| --- | --- | --- | --- | --- |
| 1 | 候选上限报告 8、代码 6 | `docs/k6-14-real-playback-failover.zh-CN.md` 与 `CrossProviderPlaybackFailover` 对比 | 新增 `PLAYBACK_MAX_CANDIDATES=8`，两处共用 | `CrossProviderPlaybackFailoverTest.defaultCandidateBoundMatchesUnifiedRouterConstant` |
| 2 | 关闭全部来源后智能替换可能回退默认集 | `PlaybackFeatureOwner.selectedSmartReplacementProviderIds()`、`PlaybackSmartReplacementPolicy` | 空集不回退，替换/解析前过滤 | 全量回归 + `UnifiedCatalogSearchAdapterTest` 全关用例 |
| 3 | 统一搜索忽略 SearchScope 与选中来源 | `SearchRoute` → `UnifiedCatalogSearchService` | 组合根传入 scope/selected，请求前过滤 | `UnifiedCatalogSearchAdapterTest` 四个范围用例 |
| 4 | 被关闭来源仍被请求 | 同上 | `enabledProviderIds` 在请求前过滤 | `disabledProviderIsNotEvenSearched` |
| 5 | `failedProviders` 并发写 | `UnifiedCatalogSearchAdapter.execute` | 主协程汇总 async 结果 | 现有失败隔离用例 |
| 6 | 本地歌曲统一卡片显示可播放但解析不到来源 | 新增队列测试首次失败：`expected:<2> but was:<null>` | 本地来源优先解析且不切在线 | `unifiedPlayableQueueIncludesOnlyPlayableCardsInDisplayOrder` |
| 7 | 停止后旧加载协程、暂停后预加载拉起播放器 | `FuoPlaybackService` 代码审计 | generation 失效、取消 job、`playWhenReady` 门禁 | Android 单元测试、全量测试 |
| 8 | 下载索引损坏中断启动、非原子写 | `AndroidDownloadRepository.load()` | `.corrupt` 备份、单条跳过、原子写 | `DownloadFileSupportTest` |
| 9 | `deleteTask(deleteFile=false)` 删除记录 | `AndroidDownloadRepository.deleteTask` | 保留 records 条目 | 全量回归 |
| 10 | ID3 整文件读内存 | `writeId3Tag` 使用 `readBytes()` | 64KB 流式前置 | `DownloadFileSupportTest.prependId3TagReplacesExistingTagWithoutLoadingWholeFile` |
| 11 | 歌单缺重命名/排序/收藏/本地歌曲入歌单 | `LocalPlaylistScreen` 与仓库接口 | 模型、编解码、仓库、UI、测试补齐 | `FileBackedLocalPlaylistRepositoryTest`、`LocalPlaylistFileCodecTest` |
| 12 | 异常 message 直接展示 | 全局 grep | `toUserFacingMessage()` 统一映射 | `UserFacingErrorMessagesTest` |
| 13 | 搜索历史/离线资产异步落盘可能丢 | `apply()` 审计 | 改 `commit()` | 代码审计 + 全量回归 |
| 14 | 性能用例 `initCause` 在 iOS 目标不可编译 | `all-tests` / `ios-shared-compile` 失败日志 | 改用公共 `Throwable(message, cause)` 构造 | 修正后的全量验收日志 |
