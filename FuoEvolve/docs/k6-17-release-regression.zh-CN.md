# K6.17 发布包关键功能回归与安装体验

## 1. 回归范围与边界（重要）

本阶段完成了 Release 包构建、R8 产物检查、关键依赖保留检查与静态配置审计；**没有在 Android 真机或模拟器上安装 Release 包执行运行时回归**。因此下表中所有运行时功能项均标记为 `NOT_RUN（Release 真机）`，不以 Debug 构建结果、JVM 测试或静态检查冒充 Release 真机通过。真机安装与 16 项运行时回归统一留待 K6.18 专项。

## 2. 发布包关键功能回归清单（16 项）

| # | 功能 | 自动化/静态证据 | Release 真机状态 |
| --- | --- | --- | --- |
| 1 | 首次启动与 3 页初始设置（音源选择、替换策略、账号） | 代码审计：`OnboardingFeatureScreen`；`allTests` 中 onboarding 16 项 | NOT_RUN |
| 2 | 音频/图片权限申请、拒绝后再次申请、永久拒绝跳系统设置、返回恢复 | `PermissionRecoveryContractTest`；`MediaStorePermissionAndIndexSyncTest` 9 项 | NOT_RUN |
| 3 | 本地音乐扫描、索引保存、权限撤销保留索引、重新授权恢复 | JVM 真实 SQLite 9 项 + `LocalMusicMigrationTest` 14 项 + `LocalMusicIndexSyncPolicyTest` 10 项 | NOT_RUN |
| 4 | 在线搜索（已启用来源、关闭来源不回退默认集） | `allTests`（shared/provider/feature 测试）；K6.2.3.1/K6.15 既有测试 | NOT_RUN |
| 5 | 统一搜索合并、来源过滤、重复来源折叠 | `allTests`；`CatalogSearchMergerOptimizationTest` 5 项 | NOT_RUN |
| 6 | 播放/暂停/切歌/队列/恢复 | `AndroidPlaybackResumePolicyTest` 2 项、`AndroidPlaybackRuntimeResumeTest` 5 项 | NOT_RUN |
| 7 | 播放失败转移、本地/下载失败不切在线、短试听不冒充完整曲目 | `CrossProviderPlaybackFailoverTest` 17 项（K6.16） | NOT_RUN |
| 8 | 歌词加载/翻译/状态栏歌词（Lyricon/ColorOS/BYD） | `BluetoothLyricsPublisherTest` 7 项、`ColorOsBridgeContractTest` 4 项；R8 seeds 保留 Lyricon 32 处 | NOT_RUN |
| 9 | 下载任务、离线资产、断点续传、取消/删除语义 | `DownloadFileSupportTest` 19 项、`OfflineAssetReconciliationTest` 10 项 | NOT_RUN |
| 10 | 本地歌单导入/导出/分享、歌单收藏 | `allTests`；K6.16 收藏与歌单测试 | NOT_RUN |
| 11 | 音源登录（WebView/Cookie/OAuth）与凭据备份/恢复 | `allTests`；凭据存储 AES-GCM + Keystore 审计；R8 保留 kotlinx.serialization 225 处 | NOT_RUN |
| 12 | 投屏/局域网播放（SSDP、局域网 HTTP 服务） | `AndroidCastDiscovery` 权限与实现审计；`feature:cast` 98 项 JVM 测试 | NOT_RUN |
| 13 | 听歌识曲（麦克风权限） | `AndroidAudioRecognitionRepository` 权限审计；`feature:recognition` 34 项 JVM 测试 | NOT_RUN |
| 14 | 应用内更新检查、下载、安装权限 | `AndroidAppUpdateController` 静态审计；`AndroidInstallerIntentPolicyTest` 3 项 | NOT_RUN |
| 15 | 后台播放、前台服务、通知权限拒绝 | Manifest 前台服务类型审计；R8 保留 MediaSessionService/ExoPlayer；`FuoPlaybackService` 代码审计 | NOT_RUN |
| 16 | 覆盖安装升级、数据保留、卸载 | `DataUpgradeSafetyTest` 3 项、数据库/设置迁移测试；版本号策略测试 | NOT_RUN |

R8 构建后的静态检查已确认：`MediaSessionService`、`ExoPlayer`、`kotlinx.serialization`、`androidx.sqlite`、Lyricon、`FuoPlaybackService`、`FuoEvolveApplication` 均在 `seeds.txt` 中保留，`mapping.txt` 中核心类名保留，构建日志无 R8 错误/缺失类告警（详见 `docs/evidence/k6-17/r8-check.txt`）。

## 3. 安装包发布体验（面向中国大陆普通用户）

### 3.1 APK 名称、图标与版本

- 应用名：`FuoEvolve`（Manifest `android:label="FuoEvolve"`）
- 图标：`mipmap-*` 各密度 `ic_launcher.png` 已配置
- 包名：`org.feeluown.mobile`
- 版本信息：设置 → 关于 → 版本显示 `BuildConfig.VERSION_NAME (VERSION_CODE)`，当前为 `364543f (98)`
- 关于页：应用信息（版本）、FuoEvolve 源代码 GitHub 链接、FeelUOwn 主项目链接；诊断入口可查看脱敏后的应用日志

### 3.2 首次启动与权限说明

- 首次启动进入 3 页初始设置：选择音源 → 选择替换/内容来源 → 账号登录（可「稍后登录」直接开始使用）
- 本地音乐页在无音频权限时显示明确面板：「需要音频权限来扫描系统音乐库」+「授权」按钮；拒绝后仍可正常使用在线搜索/播放
- 永久拒绝（系统不再弹窗）时再次点击「授权」会跳转系统应用详情页；从系统设置授权返回后 `ON_RESUME` 自动重新检查并恢复扫描（K6.17-G 新增）
- 图片权限单独提示，仅影响本地封面显示
- 麦克风权限仅在用户主动点击听歌识曲时申请

### 3.3 无网络与空态

- 网络请求失败统一转换为普通用户文案（如「网络连接失败，请检查网络后重试」），不显示内部异常/URL/凭据
- 本地音乐无歌曲时显示空态；媒体目录为空时设置页显示「暂无可用目录，刷新本地音乐后将在这里显示媒体目录」
- 搜索加载中不叠加空态；搜索无结果时显示对应空态而非技术术语

### 3.4 安装、升级、卸载说明

- **安装**：Android 8+ 需在系统设置中允许「安装未知应用」；APK 为 `arm64-v8a` 与 `x86_64` 双 ABI，主流手机使用 `arm64-v8a`
- **升级**：同一签名（同一 keystore）的新版本可直接覆盖安装，本地音乐索引、歌单、设置、下载记录保留；不同签名无法覆盖，需先卸载（会丢失应用私有数据）
- **卸载**：卸载会移除应用私有数据库、设置与加密凭据；已下载到公共目录 `Music/FeelUOwn` 的音频文件属于用户文件，卸载后不会自动删除，需要用户手动管理
- **当前 Release 包状态**：本地验证产物为 unsigned APK，**不能直接作为正式发布包分发**；正式发布必须使用发布 keystore 重新构建并签名（见 `k6-17-signing-version.zh-CN.md`）

### 3.5 已知问题

1. 正式签名 BLOCKED：当前环境没有发布 keystore，Release 包为 unsigned；
2. 全局 `cleartextTrafficPermitted="true"` 为兼容局域网自建曲库保留，公网来源以 HTTPS 为主；
3. 现代中文流行曲库真实可播放仍为 0（版权准入收紧后的已知状态），墨澜（`molan`）仍 `NOT_IMPLEMENTED`；
4. 未做 Release 真机回归、中国大陆 Wi-Fi/移动数据验收、真机升级安装验证；
5. iOS 仅共享代码编译通过，未链接/未验收；桌面端受本机 JDK 25 工具链限制未构建（K6.13 已知）；
6. 首次启动初始设置依赖在线音源目录加载，完全离线时部分来源可能显示不可用。

## 4. 结论

Release 包构建、R8 保留、权限/备份/网络配置静态审计通过；**16 项 Release 真机运行时回归全部 NOT_RUN**，不构成发布放行结论。正式发布前必须在 K6.18 完成真机回归与正式签名。
