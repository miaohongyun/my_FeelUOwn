# K6.21-F 个人音乐库真实端到端验收审计

- 日期：2026-12-23；分支 `work/android-community-discovery`；基线 HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）。
- 范围：F1 收藏、F2 歌单、F3 播放历史、F4 本地音乐、F5 下载与离线、F6 家庭用户闭环。
- 方法：只读生产代码与测试审计；不修改生产代码、不写历史报告、不提交。
- 结构化证据：`docs/evidence/k6-21/personal-library-e2e.json`。
- **总判定：代码侧部分具备（PARTIAL）；真机端到端全项 NOT_RUN；「收藏 + 歌单 + 历史 + 下载 + 离线」未形成普通家庭用户可完成的闭环（NO-GO）。**

## 0. 验证层级界定（绝对纪律）

| 层级 | 本次状态 | 说明 |
|---|---|---|
| 自动化单元 / Mock / 内存存储 / sqlite-jdbc | **已存在并覆盖部分逻辑** | K6.20 回归 `620 suites / 3720 tests / 0 failures`（`docs/evidence/k6-20/automated-regression-summary.txt`），其中含个人音乐库相关 JVM/AndroidHost 测试；属代码逻辑证据 |
| Android 仪器测试 / `androidTest` / `connectedAndroidTest` | **不存在** | 全仓 `src/androidTest` 0 文件、`@RunWith(AndroidJUnit4)` 0 命中；`gradle/ci-verification.gradle.kts:71-81` 的 `ciAndroidTest` 仅是 Android host 单测 + 编译检查，**不连接真机** |
| 真机端到端（安装、权限、MediaStore、断网、重启、出声） | **全部 NOT_RUN** | `adb devices` 无设备；`FUO_SIGNING_*` 环境变量 0 项（无正式 Release 制品）；无中国大陆家庭 Wi-Fi / 移动数据 / 真人听音验收 |

以下任何「支持」仅代表生产代码路径存在及/或单元/Mock 测试覆盖，**绝不代表真机端到端通过**。

## 1. F1–F6 逐项代码 / 测试覆盖矩阵

| 项 | 生产代码事实 | 自动化单元/Mock 覆盖 | 真机端到端 | 真实缺口 |
|---|---|---|---|---|
| **F1 收藏** | **仅歌单/艺人/专辑收藏，无歌曲本地收藏**：`FavoriteCatalog.kt:9-43` 定义 `Song/Playlist/LocalPlaylist` 类型契约，但 `localPlaylistFavorites()` 只映射本地歌单 `isFavorite`；`MineHomeFeatureSection.kt:203-204` 接线首页「收藏」筛选。Provider 收藏走 `KotlinProviderRepository.kt:364-378` → `NeteaseProvider.kt:448-505` / `QQMusicUserLibrary.kt:50-81`；`ProviderDetailRoutes.kt:264-275,497-508` 的 `ProviderFavoriteButton` 只出现在歌单与艺人/专辑详情页；`ProviderDetailOwners.kt:527-529` 仅映射 Artist/Album；`CoreTrackPort` 无收藏方法 | `FavoriteCatalogTest` 7 项（仅本地歌单收藏契约、类型键分离）；`ProviderDetailFeatureTest` 3 项（Provider 歌单/条目收藏 Mock） | NOT_RUN | ① **无「收藏歌曲」入口与本地歌曲收藏表**，`FavoriteResourceType.Song` 只是常量；② 网易云 `setResourceFavorite` 明确拒绝 song 类型（`:504`），且需账号登录；③ 公开网络音源（K6.20 `publicweb-aggregate`）与社区音源继承 `ProviderSupport.kt:383-390` 默认「不支持收藏」；④ 无跨来源歌曲身份关联收藏（仅 `RecordingIdentityMatcher` 服务统一曲库，不服务收藏） |
| **F2 歌单** | `FileBackedLocalPlaylistRepository.kt:33-203` 提供 create/delete/addTrack/removeTrack/rename/moveTrack/importPlaylist/export/setFavorite，`.fuo`（TOML）持久化；`AndroidLocalPlaylistRepository.kt:9-76` 以 `filesDir/collections` 原子写落盘；`LocalPlaylistFeature.kt:84-460` 状态机；`LocalPlaylistFeatureFactory.kt:92-201` 映射在线/本地混合曲目；`PlaylistActionController.kt:29-141` 在线 Provider 歌单增删受登录与能力门控 | `FileBackedLocalPlaylistRepositoryTest` 3（内存存储下创建/增删/重命名/排序/收藏/导入导出/在线本地混合持久化）、`LocalPlaylistFileCodecTest` 6、`LocalPlaylistRepositoryTest` 2、`LocalPlaylistFeatureTest` 1、`PlaylistActionControllerTest` 2、`LocalPlaylistFeatureOwnerParityTest` 1 | NOT_RUN | ① **URI 正则过窄**：`LocalPlaylistRepository.kt:152-154` `songUriPattern = ^fuo://([A-Za-z0-9_]+)/songs/([A-Za-z0-9_-]+)$`，`LocalPlaylistFeatureFactory.kt:186-191` 同样拒绝含 `-` 的 providerId；因此 `publicweb-aggregate`、`changqing-independent`、`music-downloader-v6-legal` 等 20+ 个带连字符的 Provider 歌曲**无法加入本地歌单**，导入时按不支持行跳过；② Android 真机文件原子写（`output.fd.sync()`、`renameTo`）无仪器测试；③ 在线歌单增删改需各 Provider 登录与能力，家庭默认匿名场景不可用 |
| **F3 播放历史** | `ListeningHistoryRecorder.kt:39-216` 基于 `PlaybackState` 记录开始/暂停检查点（30s `LISTENING_CHECKPOINT_INTERVAL_MS`）/Ended/Error/Stopped/Changed，`isQualifiedListening`（`:263-269`）用播放时长阈值；`ListeningHistoryContracts.kt:191-247` 契约；`ListeningHistoryStore.kt:41-88` SQLDelight 落盘与 `clear()`；`ListeningHistoryRecorder.kt:395-439` 资源身份键 = `Type:sourceId.length:sourceId:resourceId`，`logicalPlaybackTrack()` 将替换曲回溯到逻辑曲；`ListeningHistoryMineContent.kt` 展示 | `ListeningHistoryRecorderTest` 7（暂停恢复真实计时、Loading 不计、重播新会话、分段连续、短播放不合格、智能替换保留逻辑曲并记 ResolvedSource、歌手/专辑/歌单维度）、`ListeningHistoryContextSessionTest` 3、`ListeningHistoryReadModelTest` 3、`ListeningHistoryResolvedSourceTest` 1、`DesktopListeningHistoryDriverFactoryTest` 1 | NOT_RUN | ① **不同来源同曲不归并**：身份键含 `sourceId`，跨 Provider 的同一首歌会记成不同 `resourceKey`；② `finalizeActive` 仅在状态切换/进程内触发，进程被杀/突然断电时最后 ≤30s 播放时长丢失（仅检查点已落盘）；③ 无历史清理的 UI/数据库仪器验证；④ SQLite 多进程并发与重启恢复仅 JVM 驱动测试 |
| **F4 本地音乐** | `MainActivity.kt:67-74,96-109,356-360` 按 Android 版本申请 `READ_MEDIA_AUDIO`/`READ_EXTERNAL_STORAGE`，ON_RESUME 复查并调用 `localMusic.onPermissionChange`；`LocalMusicFeature.kt:164-230` 权限恢复后自动 `ensure()`、首次/过期扫描；`AndroidIndexedLocalMusicRepository.kt` + `LocalMusicIndexSyncCoordinator.kt:33-150` 指纹+签名增量扫描、`AccessDenied/QueryReturnedNull` 保留既有索引、取消不写半成品；`AndroidLocalMusicRepository.kt:212-291` MediaStore 查询、`:357-400` 同目录 `.lrc` 与 App `lyrics/` 目录歌词关联、`:473-503` 元数据覆盖与 MediaStore 回写、`:579-620` 目录排除与最短时长过滤 | `LocalMusicIndexSyncPolicyTest` 10、`LocalMusicMigrationTest` 14（真实 sqlite-jdbc 升级/回滚）、`LocalMusicFeatureTest` 1、`LocalMusicOwnershipTest` 2、`LocalMusicPresentationTest` 7、`AndroidCoalescingLocalMusicRepository` 关联逻辑 | NOT_RUN | ① 所有 MediaStore / ContentObserver / `filesDir` / 权限弹窗逻辑**无 Android 仪器测试**；② 目录「包含/排除」通过 `excludedDirectoryIds` 过滤实现，无用户可见的目录勾选 UI 测试；③ 文件移动/删除依赖 `ContentObserver` 与指纹比对，未做真机文件管理器增删改验证；④ 权限撤销期间保留索引是代码承诺，未做真机撤销/恢复验证；⑤ `queryLyrics()` 仅 `SDK >= Q`，旧机同目录 `.lrc` 不会自动关联 |
| **F5 下载和离线** | `DownloadFeature.kt:185-199`（Feature 层 `canDownload` fail-closed 门控，默认 `:63 = false`）、`DownloadFeatureFactory.kt:79` 绑定 `canDownloadTrack`、`TrackLicense.kt:129-156,228`（唯一权威决策，不读 `playLicense`，UNKNOWN 一律拒绝）、`AndroidDownloadRepository.kt:41,105-116,202-223,242-255`（Feature + Repository 双层 + pause/resume/retry/runTask 三处重查许可）；`:304-397` ETag/If-Range 断点续传、`:635-687` 启动对账清理、`:691-700` FLAC 容器复检、`:445-500` Android Q MediaStore 写入；`AndroidOfflineAwareDownloadRepository.kt:51-84` + `AndroidOfflineAssetStore.kt` + `OfflineAssetReconciliation.kt` 离线资产双向对账；`PlaybackFeatureOwner.kt:355-363` `preferDownloaded()` 优先本地离线文件；`FuoDownloadService.kt` 前台任务通知 | `DownloadFeatureTest` 2（含「许可拒绝不 resolve/不入队」）、`DownloadFeatureQualityPolicyTest` 3、`TrackLicenseTest` 17、`TrackLicensePresentationTest`、`DownloadFeatureBindingTest` 1、`OfflineAssetTest` 2、`OfflineAssetReconciliationTest` 10、`DownloadFileSupportTest` 19、`DownloadRangeValidationTest`、`DownloadQualitySelectionTest` | NOT_RUN | ① **合法可下载曲目极窄**：全仓仅 `K69NewProviders.kt:259-307`（`music-downloader-v6-legal`，Internet Archive `opensource_audio` 逐曲核实公有领域）会置 `downloadLicense=true`；其余全部 Provider（含 K6.20 `publicweb-aggregate` 与主流中文在线源）均为 `false`/UNKNOWN，按纪律**正确拒绝**；② `AndroidDownloadRepository` 的 HttpURLConnection、MediaStore `IS_PENDING`、`copyToTarget`、`.lrc` 落盘、进程重启 `load()` 均**无仪器测试**；③ 网络中断/暂停恢复/重试仅有状态机与断点参数逻辑，无真实弱网与断网续传验证；④ 下载文件删除与权限撤销后的媒体库一致性未做真机验证 |
| **F6 家庭用户闭环** | 在线搜索→播放链路存在；本地/离线播放路由存在（`PlaybackFeatureOwner.kt:355-363`、`AndroidIndexedLocalMusicRepository.kt:286-315`）；本地歌单支持在线/本地混合条目（`LocalPlaylistFeatureFactory.kt:92-127`） | 各环节点状单测存在 | **NOT_RUN，且代码侧不可闭合** | ① 在线搜索命中的中文流行歌（K6.20 新增 B 类 `publicweb-aggregate`）**不可收藏歌曲**（F1）、**不可加入本地歌单**（F2 URI 正则）、**不可下载**（F5 许可门控）；② 家庭用户默认可下载的只有 `music-downloader-v6-legal` 的公有领域/CC 馆藏，无法覆盖「搜索中文流行歌→下载→断网听」；③ 无断网 + 重启 App + 播放本地/离线歌曲的真机闭环验证 |

## 2. 12 问中「收藏 / 歌单 / 历史 / 下载 / 离线是否形成闭环」依据

**回答：否（PARTIAL / 代码侧多点具备，未形成闭环；真机 NOT_RUN）。**

1. **收藏不是歌曲级闭环**：`FavoriteCatalog.kt` 中 `FavoriteResourceType.Song` 无写入口；`ProviderDetailRoutes.kt` 只在歌单/艺人/专辑详情显示收藏按钮；`NeteaseProvider.kt:500-505` 明确拒绝 song 收藏；`ProviderSupport.kt:386-390` 默认拒绝；跨域身份（`RecordingIdentityMatcher`）未用于收藏。`FavoriteCatalogTest` 7 项仅证明本地歌单收藏契约，不证明歌曲收藏存在。
2. **歌单可闭合但存在来源断点**：`FileBackedLocalPlaylistRepositoryTest` 覆盖创建/重命名/排序/收藏/增删/导入导出/重启重载与在线本地混合；但 `LocalPlaylistRepository.kt:152-154` 与 `LocalPlaylistFeatureFactory.kt:186-191` 拒绝带连字符的 providerId，使 K6.x 多数来源歌曲无法入单。
3. **历史可记录但不跨来源归并**：`ListeningHistoryRecorderTest` 7 项覆盖中断/完成/排序（读模型）/时长资格/替换回溯；`ListeningHistoryStore.clear()` 提供清理；但身份键 `ListeningHistoryRecorder.kt:435-439` 含 sourceId，不同来源同曲不归并；重启恢复靠 SQLDelight 持久化（仅 JVM 驱动测试）。
4. **下载许可门控严格且正确，但覆盖范围决定闭环失败**：`evaluateDownloadPermission`（`TrackLicense.kt:129-156`）与 `DownloadFeature.kt:185-199`、`AndroidDownloadRepository.kt:41,105-116,202-223,242-255` 形成 fail-closed 多层门控，UNKNOWN 一律拒绝，在线播放许可 ≠ 下载许可，符合纪律；但全仓仅 `music-downloader-v6-legal` 放行，无法让普通用户下载其搜索到的主流中文歌曲。
5. **离线资产与播放路由有代码链路**：`AndroidOfflineAwareDownloadRepository.kt` + `AndroidOfflineAssetStore.kt` + `OfflineAssetReconciliation.kt` 对账，`PlaybackFeatureOwner.kt:355-363` 优先离线 URI，`AndroidIndexedLocalMusicRepository.kt` 把离线资产并入本地索引；但**无断网/重启/真机播放验证**。
6. **结论**：功能点状代码与 Mock 测试覆盖较完整，许可门控正确；但「收藏歌曲」缺失、歌单 URI 限制、可下载曲目范围极窄、零仪器测试与零真机验收，使家庭用户闭环**不成立**。

## 3. 测试清单（F 相关，均为 JVM / AndroidHost 单元或 Mock）

| 类别 | 文件 / 套件 | 用例数 |
|---|---|---|
| 领域模型 / 许可 | `core/model`：`LocalLibraryEnhancementTest`、`LocalLibraryModelsTest`、`TrackLicenseTest` | 6 + 6 + 17 |
| Feature 状态机 | `feature/download`：`DownloadFeatureTest`、`DownloadFeatureQualityPolicyTest`；`feature/localmusic`：`LocalMusicFeatureTest`；`feature/localplaylist`：`LocalPlaylistFeatureTest`；`feature/playback`：`ListeningHistoryRecorderTest`、`ListeningHistoryContextSessionTest`、`ListeningHistoryReadModelTest`、`ListeningHistoryResolvedSourceTest` | 2+3+1+1+7+3+3+1 |
| 共享仓库 / 绑定 | `shared`：`FavoriteCatalogTest`、`FileBackedLocalPlaylistRepositoryTest`、`LocalPlaylistFileCodecTest`、`LocalPlaylistRepositoryTest`、`PlaylistActionControllerTest`、`LocalPlaylistFeatureOwnerParityTest`、`DownloadFeatureBindingTest`、`OfflineAssetTest`、`LocalMusicOwnershipTest`、`LocalMusicPresentationTest`、`DownloadRangeValidationTest`、`DownloadQualitySelectionTest`、`TrackLicensePresentationTest`、`ListeningHistoryPlaylistMetadataRepositoryTest`、`SearchHistoryPolicyTest` 等 | 见 JUnit XML |
| Android JVM（真实 sqlite-jdbc 或纯策略） | `androidApp:testDebugUnitTest`：`LocalMusicIndexSyncPolicyTest`(10)、`LocalMusicMigrationTest`(14)、`OfflineAssetReconciliationTest`(10)、`DownloadFileSupportTest`(19) | 18 套件 / 117 用例（含其他模块） |
| Android 仪器 / 真机 E2E | **无** | 0 |

## 4. 解除条件

1. 补本地歌曲收藏存储与入口，或明确产品定义「收藏 = 本地歌单 + Provider 歌单/艺人/专辑收藏」并统一 UI。
2. 放宽 `.fuo` `songUriPattern` 与 `toLocalPlaylistTrackForFeature()` 对连字符 providerId 的限制，使 K6.x 来源可入本地歌单。
3. 在保持逐曲许可 fail-closed 前提下，取得合法可下载且覆盖家庭用户实际曲库来源的授权；不为凑闭环放宽 UNKNOWN。
4. 新增 `androidTest` 仪器用例覆盖存储权限、首次/增量扫描、MediaStore、下载断点/完整性/删除、断网重启播放；最终在有正式签名 Release 包的 Android 真机与家庭网络完成 F1–F6 端到端验收。
