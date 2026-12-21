# K6.15 生产链路审计（Android 核心功能）

- 基线提交：`45b9f47d4b2d46e4485b82699738db107db07bf8`
- 工作分支：`work/android-community-discovery`
- 审计范围：搜索、播放、下载、本地音乐、歌单、设置与异常恢复在 Android 生产链中的实际接线，而非仅有模型/测试的实现。
- 方法：先读真实调用链与组合根，再决定是否修改；不新增 Provider、不重构播放器、不重写持久化层。

## 1. 分类结论

### 1.1 已实现并进入生产链

| 链路 | 生产入口 | 证据 |
| --- | --- | --- |
| Android 组合根 | `AndroidAppContainer` | 提供 `unifiedCatalogSearchService`、`searchController`、`playbackFeatureOwner`、`playbackEngine`、`FuoPlaybackService`、`AndroidDownloadRepository` |
| 统一搜索 | `SearchRoute` → `UnifiedCatalogSearchService` → `CatalogSearchMerger` → `CatalogPresentationMapper` | 搜索页真实收集 `unifiedCatalog.state`，按 `SearchScope` 与启用集合过滤 |
| 播放路由 | `PlaybackFeatureOwner` → `PlaybackSmartReplacementPolicy` → `CrossProviderPlaybackFailover` → `FuoPlaybackService` (ExoPlayer) | 候选上限、失败转移、预加载、恢复会话均在生产链 |
| 下载 | `AndroidDownloadRepository` → `FuoDownloadService` → `AndroidOfflineAwareDownloadRepository` → `AndroidOfflineAssetStore` | 权限唯一入口 `evaluateDownloadPermission()`，索引落盘与断点续传 |
| 本地音乐 | `AndroidIndexedLocalMusicRepository` → `AndroidCoalescingLocalMusicRepository` → `LocalMusicFeature` | SQLite 增量索引、流式 SHA-256、权限回调 |
| 本地歌单 | `FileBackedLocalPlaylistRepository` / `AndroidLocalPlaylistRepository` → `LocalPlaylistScreen` | 重命名、排序、收藏、本地文件曲目均在 UI 与持久化中接线 |
| 设置与恢复 | DataStore + 旧 SharedPreferences 恢复、播放队列/恢复会话、搜索历史、离线资产 | 本阶段补齐同步落盘和损坏索引备份 |

### 1.2 部分页面使用

- 统一歌单的“收藏”状态保存在歌单自身，首页“我的-收藏”聚合入口尚未联动筛选；本阶段未扩大改动范围。
- `showProviderDetails` 只有服务 API 与测试覆盖，生产 UI 默认关闭，普通用户看不到 Provider 内部字段；没有新增排障设置项。
- 统一搜索在首页只展示前 3 条预览，完整结果在“统一曲库”标签页。
- `UnifiedPlaybackRouter` 的生产使用是 `PlaybackSmartReplacementPolicy` 的预排序与诊断快照，真正的 ExoPlayer 播放仍由原播放链执行。

### 1.3 只有接口或测试

- `UnifiedPlaybackRouter` 的 rights/capabilities/health/region 四项强制门禁在生产 `UnifiedPlaybackRoutePlanner` 中仍关闭；本阶段明确职责边界，不把原型当作独立播放器（见 `k6-15-search-and-playback.zh-CN.md`）。
- 原创授权曲库导入器仍是工具/测试夹具，真实授权曲目为 0。
- K6.13 的本地曲库匹配、音质分级已进入搜索展示和本地扫描，但没有引入新的在线无损母带来源。

### 1.4 有实现但存在异常边界（本阶段修复或记录）

| 风险 | 处理 |
| --- | --- |
| 候选上限 K6.14 报告写 8、`CrossProviderPlaybackFailover` 实际 6 | 统一为 `PLAYBACK_MAX_CANDIDATES = 8`，代码/测试/报告一致 |
| 用户关闭全部来源后智能替换仍可能回退默认集 | `PlaybackFeatureOwner` 与 `PlaybackSmartReplacementPolicy` 均保持空集 |
| 统一搜索忽略 `SearchScope` 与选中来源，且已关闭来源仍被请求 | 请求前过滤，已关闭来源不发起网络请求 |
| `failedProviders` 在并发协程里写普通列表 | 改为主协程汇总 `async` 结果 |
| 本地歌曲在统一搜索显示“可播放”但解析不到来源 | 本地来源优先解析，避免自动切到在线来源 |
| 停止播放后旧加载协程可能继续播放；暂停后预加载把播放器拉起 | 失效 generation、取消任务、`playWhenReady` 门禁 |
| 下载 JSON 单条损坏导致启动中断；索引非原子写 | `.corrupt` 备份、单条跳过、原子写、损坏目录可恢复 |
| `deleteTask(deleteFile=false)` 删除记录但保留文件 | 修正为保留记录、只移除任务 |
| ID3 写入整文件读入内存 | 64KB 缓冲流式前置 |
| 歌单缺少重命名/排序/收藏/本地文件曲目 | 模型、编解码、仓库、UI、测试补齐 |
| 异常 message 直接展示给用户 | 统一 `toUserFacingMessage()` 映射 |

### 1.5 已完整、不重复开发

- 不新增第三方 Provider；13 个目标的接入状态沿用 K6.14 矩阵。
- 不重写 ExoPlayer 播放器、不替换 SQLite/DataStore、不新增平台商务合作或原创授权曲库。
- 不删除用户已有本地音乐、下载文件、歌单或播放记录；损坏数据采用备份/跳过而非删除。

## 2. 剩余风险（本阶段未做）

- 真机、模拟器、adb、设备抓包、设备 Wi-Fi/移动数据切换、App 持续播放验收留到 K6.18。
- 中国大陆直连网络未验证；所有历史真实网络证据均来自本机代理，不等于大陆直连。
- 现代中文流行真实可播放覆盖仍为 0；本阶段不以新增歌曲数量作为验收指标。
- 600 候选统一搜索合并在 JVM 实测约 2.3 秒，见性能报告；真实设备耗时未测。
- 首页“收藏”聚合与歌单收藏字段尚未联动；搜索历史/返回状态恢复未做手势级回归。
- 下载目录权限撤销、MediaStore pending 写入失败清理、本地索引 `onUpgrade` 旧表影响仍需设备侧专项。

## 3. 判定

工程侧：核心链路缺陷已按证据修复并通过自动化回归（见 `k6-15-test-and-build.zh-CN.md`）。
曲库侧：本阶段没有新增真实中文歌曲，中文商业曲库可播放缺口未改变，不能判为曲库 GO。
