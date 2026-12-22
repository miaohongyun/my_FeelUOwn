# K6.17 Android 权限、隐私与凭据安全审计

## 1. 审计范围

逐项审计 `androidApp/src/main/AndroidManifest.xml` 声明的权限、Release 合并后的权限、SharedPreferences/文件/数据库中的敏感数据、日志输出、备份规则、凭据存储与更新安装链路。

## 2. 权限逐项核对

源码 Manifest 共声明 17 项权限，**全部有真实产品功能使用，没有发现可删除的闲置权限**：

| 权限 | 用途 | 代码证据 |
| --- | --- | --- |
| `INTERNET` | 在线音源搜索/播放/下载/登录 | 全应用网络请求 |
| `ACCESS_NETWORK_STATE` | 蜂窝/Wi-Fi 音质策略 | `AndroidAppContainer` 读取 `ConnectivityManager` |
| `ACCESS_WIFI_STATE` | 局域网投屏发现 | `AndroidCastDiscovery` 读取 `WifiManager` |
| `CHANGE_WIFI_MULTICAST_STATE` | SSDP 多播发现 | `AndroidCastDiscovery.createMulticastLock()` |
| `FOREGROUND_SERVICE` | 播放/下载/后台任务 | `FuoPlaybackService`、`FuoDownloadService`、WorkManager |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | 播放前台服务 | Manifest `foregroundServiceType="mediaPlayback"` |
| `FOREGROUND_SERVICE_DATA_SYNC` | 下载/迁移前台服务 | Manifest `foregroundServiceType="dataSync"` |
| `POST_NOTIFICATIONS` | 播放通知、OAuth 设备码、歌单迁移通知 | `AndroidOAuthDeviceCodeAssistant`、`MainActivity` |
| `REQUEST_INSTALL_PACKAGES` | 应用内自更新安装 APK | `update/AndroidAppUpdateController.canRequestPackageInstalls()` |
| `RECORD_AUDIO` | 听歌识曲（仅用户主动触发） | `AndroidAudioRecognitionRepository`、`MainActivity` 权限申请 |
| `READ_MEDIA_AUDIO` | 扫描本地音乐 | `MainActivity`、`AndroidIndexedLocalMusicRepository` |
| `READ_MEDIA_IMAGES` | 本地封面/歌单封面 | `MainActivity` |
| `READ_EXTERNAL_STORAGE`（maxSdk 32） | Android 12 及以下读取本地音频 | `MainActivity.audioPermissions()` |
| `WRITE_EXTERNAL_STORAGE`（maxSdk 28） | Android 9 及以下保存更新 APK | `AndroidAppUpdateController`、`AppUpdateSavePermissionActivity` |
| `BYDAUTO_INSTRUMENT_COMMON/GET/SET` | 比亚迪车机仪表歌词（`Class.forName` 探测，仅 BYD 车机生效） | `BydInstrumentPermissions`、`BydInstrumentLyricsPublisher` |

Release 合并后 Manifest 共 20 项，多出的 3 项为依赖库合并注入：

- `android.permission.WAKE_LOCK`：androidx.work / media3 后台任务与播放；
- `android.permission.RECEIVE_BOOT_COMPLETED`：androidx.work WorkManager 重启后恢复后台任务；
- `org.feeluown.mobile.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`：androidx.core 内部广播保护，应用自用。

上述 3 项已在 `docs/evidence/k6-17/manifest-audit.txt` 中单列说明。

## 3. 敏感权限与降级策略

- `RECORD_AUDIO`：仅听歌识曲入口触发申请，不申请则功能不可用但不影响播放/搜索/下载；拒绝后应用不崩溃。
- `POST_NOTIFICATIONS`：Android 13+ 拒绝只影响通知可见性；播放前台服务与 WorkManager 迁移任务仍可运行（`MainActivity` 注释明确说明）。OAuth 设备码复制通过剪贴板通知，拒绝通知时仍可复制验证码（`OAuthUserCodeCopyReceiver`）。
- `REQUEST_INSTALL_PACKAGES`：仅应用内更新使用；未授权时跳转系统「安装未知应用」设置页，不强制安装。
- `READ_MEDIA_IMAGES`：拒绝时仅影响本地封面显示，不影响本地音频扫描与播放（`LocalMusicImagePermissionPanel` 单独提示）。
- `BYDAUTO_INSTRUMENT_*`：普通手机上系统不存在这些权限/类，`Class.forName` 探测失败直接跳过，不弹窗、不影响启动。

## 4. 备份与数据提取规则

新增并接入：

- `android:fullBackupContent="@xml/full_backup_content"`（Android 11 及以下）
- `android:dataExtractionRules="@xml/data_extraction_rules"`（Android 12+ 云备份与设备迁移）

排除：

- `sharedpref/provider_credentials_v2.xml`（AES-GCM 加密登录凭据）
- `file/provider_http_cache.json`（网络响应缓存，审计时发现原规则误写为 `provider_http_cache.xml`，已修正）
- `sharedpref/fuo_playback_queue.xml`、`fuo_playback_resume.xml`（播放队列与恢复状态）
- `sharedpref/fuo_app_update_state.xml`（更新下载状态）

保留：`fuo_settings`（用户设置）、歌单、本地音乐索引与下载索引等用户数据，便于换机迁移。

`ReleaseConfigurationAuditTest.manifestReferencesBackupRulesAndBackupRulesExcludeCredentials` 校验 Android 11 与 Android 12+ 两个分支都排除了上述敏感文件，并确认未误排除 `fuo_settings`。

## 5. 凭据存储

- 登录凭据：`AndroidProviderCredentialStore` 使用 Android Keystore 中 AES-256-GCM 密钥加密后写入私有 SharedPreferences `provider_credentials_v2`；密钥不出 Keystore。
- 旧版 Cookie 输入：`migrateLegacyIfNeeded()` 在首次读取时迁移到加密存储。
- 凭据导出备份：`AndroidProviderCredentialBackup` 使用 AES-GCM + PBKDF2-HMAC-SHA256（用户口令派生密钥），导出文件由用户主动选择保存位置。
- 本地音乐数据库、下载索引：应用私有目录；不含登录凭据。

## 6. 日志脱敏

审计发现 `FlacHttpTransport.kt`、`InternetArchiveClient.kt`、`LosslessEnhancer.kt` 中 8 处日志直接输出完整 URL，可能包含 Subsonic/Navidrome 的 `u/t/s/p` 参数与 Internet Archive 签名参数。

修复：

- 新增 `lossless/SensitiveUrlLog.kt`：`redact(raw)` 仅保留 `scheme://host[:port]/path`，移除 query/fragment/userinfo，路径超过 120 字符截断，非法 URL 返回 `<invalid-url>`；
- 8 处日志全部改为 `SensitiveUrlLog.redact(...)`；
- `SensitiveUrlLogTest` 5 项测试通过（token/salt、签名参数、userinfo、fragment/超长路径、非法 URL）。

## 7. 用户隐私说明（发布口径）

- 应用不内置社区脚本、不静默上传本地音乐文件；
- 本地音乐扫描仅读取用户授权后的系统媒体库，索引保存在应用私有数据库；
- 登录凭据仅保存在本机并由 Android Keystore 加密，不随系统云备份/设备迁移复制；
- 听歌识曲仅在用户点击后使用麦克风；
- 应用内更新仅在用户确认后下载 APK 并请求系统安装；
- 日志查看入口为诊断用途，网络 URL 已脱敏。

## 8. 结论

权限集合与产品功能一一对应，无闲置权限可删；敏感凭据加密存储且排除备份；日志脱敏有测试保护；备份规则有静态审计测试。**隐私与权限审计通过（工程层面）**；真机权限弹窗与系统备份实际行为仍留待 K6.18。
