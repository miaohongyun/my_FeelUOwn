# K6.17 网络、前台服务与后台运行发布检查

## 1. 网络安全配置审计

`androidApp/src/main/res/xml/network_security_config.xml` 现状：

- `base-config cleartextTrafficPermitted="true"`：为既有配置，用于支持用户自建局域网曲库（Navidrome / Alist / WebDAV 的 `http://IP:port` 直连），本次**未新增放宽**；
- `domain-config` 列出的域名（网易云 `music.163.com`、`music.126.net` 等；QQ 音乐 `qqmusic.qq.com`、`c6.y.qq.com` 等；B 站 `hdslb.com`、`bilivideo.com` 等）均为既有配置，未扩大范围；
- **未关闭 TLS**：未出现 `<trust-anchors>` 覆盖、未信任用户 CA（无 `src="user"` / `src="raw"`），系统默认信任锚保持不变；
- Manifest 未设置 `android:usesCleartextTraffic="true"`，未设置 `debuggable`。

`ReleaseConfigurationAuditTest.networkSecurityConfigKeepsSystemTrustAndDoesNotAddUserCertificates` 与 `manifestDoesNotEnableDebuggableReleaseFlags` 已固化上述约束。

### 明文 HTTP 使用面

- 在线音源与社区来源接口均为 HTTPS；B 站播放地址在 `BilibiliContentProvider` 中主动将 `http://` 升级为 `https://`；
- Internet Archive 客户端 `InternetArchiveUrlSecurity` 明确拒绝 `http://` 重定向与播放地址；
- QQ 音乐部分 CDN 地址历史上为 `http://isure.stream.qqmusic.qq.com/...`，已在 `domain-config` 中按既有域名放行；
- 局域网自建曲库由用户主动填写 `http://192.168.x.x:port`，属于产品功能。

### 已知风险与说明

全局 `cleartextTrafficPermitted="true"` 允许任意明文 HTTP，这是为了不破坏局域网自建曲库功能而保留的既有设计。对公网来源，应用层已尽可能要求 HTTPS。该项作为**已知问题**记录在发布说明中；若后续要收紧，需要同时为局域网场景设计可控方案（如用户显式开启「允许局域网 HTTP」），不能在未提供替代方案前直接关闭导致功能回归。

## 2. 请求超时与失败处理

- 统一 Provider 网络客户端 `ProviderNetwork.kt` 配置 `HttpTimeout`：连接超时 10s、请求超时 30s、Socket 超时 30s；
- 社区来源接口按 API 配置 8–14s 超时；
- 超时/传输失败由 `ProviderFailureMapping` 归类并转换为用户可见提示（`UserFacingErrorMessages` 统一文案，如「网络连接失败，请检查网络后重试」），不泄露内部异常信息；
- 播放失败转移在 K6.16 已限制重试与候选数量，不无限重试；本地/下载文件失败不切换在线来源。

## 3. 前台服务与后台任务

| 组件 | 类型 | 声明 | 行为 |
| --- | --- | --- | --- |
| `FuoPlaybackService` | Media3 `MediaSessionService` | `foregroundServiceType="mediaPlayback"`，`exported=true`（系统媒体控件需要） | 播放/暂停/切歌/通知/耳机断开处理；`START` 行为由 Media3 管理 |
| `FuoDownloadService` | 前台服务 | `foregroundServiceType="dataSync"`，`exported=false` | 下载任务进行中显示常驻通知；无活动任务自动 `stopService`；`START_NOT_STICKY` |
| WorkManager `SystemForegroundService` | 前台服务 | `foregroundServiceType="dataSync"`，`tools:node="merge"` | 歌单迁移等长任务使用 |

- 通知渠道在 `onCreate` 创建（`fuo_downloads` 等），Android 8+ 必需；
- 下载服务 `update()` 在活动任务数为 0 时停止服务，避免空转。

## 4. 通知权限被拒绝

- Android 13+ `POST_NOTIFICATIONS` 被拒绝时，前台服务仍可启动，只是通知不显示在通知栏；播放控制仍可通过应用内与系统媒体会话可用；
- 歌单迁移 Worker：权限仅影响进度通知可见性，WorkManager 前台任务仍按用户显式操作启动（`MainActivity` 注释明确）；
- OAuth 设备码复制：`OAuthUserCodeCopyReceiver` 负责复制到剪贴板，通知被拒绝不影响复制动作本身。

## 5. 省电与网络恢复

- 应用未申请 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 白名单，不诱导用户关闭省电；
- 受控目录每日检查：`AndroidSourceUpdateWorker` 使用 `PeriodicWorkRequest` 24h + `NetworkType.CONNECTED` + `ExistingPeriodicWorkPolicy.KEEP`（幂等，不重复排队）；
- 社区发现：`AndroidCommunityDiscoveryWorker` 周期任务 + `NetworkType.CONNECTED`；
- 歌单迁移：`OneTimeWorkRequest` + `NetworkType.CONNECTED` + `BackoffPolicy.LINEAR` 退避；
- 网络恢复后由 WorkManager 约束自动重新调度，不需要应用常驻后台轮询。

## 6. 进程回收与恢复

- 播放队列与恢复状态持久化在 `fuo_playback_queue` / `fuo_playback_resume`；
- 进程被系统回收后重新启动由 `AndroidPlaybackQueueStore` 读取快照并与恢复会话对账；
- 自动化：`AndroidPlaybackResumePolicyTest` 2 项、`AndroidPlaybackRuntimeResumeTest` 5 项通过（JVM 逻辑层，非真机进程回收实测）。

## 7. 未覆盖项（NOT_RUN）

- 真机/模拟器前后台切换、锁屏、系统低内存杀进程、厂商省电策略（MIUI/ColorOS/鸿蒙）实测；
- 真机通知权限拒绝后的通知栏/媒体控件实际表现；
- 中国大陆 Wi-Fi / 移动数据网络切换与弱网恢复实测。

以上统一留待 K6.18 真机与网络专项，不以本次静态审计或 JVM 测试替代。

## 8. 结论

**网络与后台运行发布检查通过（静态/配置/自动化层面）**：未关闭 TLS、未新增放宽域名、未信任用户 CA；前台服务类型与权限匹配；通知拒绝不阻断核心功能；后台任务有网络约束与退避。全局明文 HTTP 为既有局域网功能所需，作为已知问题记录；真机行为 NOT_RUN。
