# K6.17 缺陷修复前后对照

所有修复均先定位生产代码缺陷，再补自动化测试防止回归；未删除测试、未降低断言。

## 1. MediaStore 权限异常被吞导致本地音乐索引被清空（P0，K6.17-A）

- **修复前**：`AndroidIndexedLocalMusicRepository.queryAudioRowsFromMediaStore()` 内部 `catch (_: SecurityException) { null }` 把系统查询抛出的权限异常吞掉，返回 `null`；外层 `refreshDatabase()` 把它当成「系统里没有歌」，用空列表调用 `syncIndex()`，直接删除索引中的全部本地歌曲记录、目录与 `initialized/fingerprint` 元数据。`MediaStoreAccessDeniedException` 永远不会触发。
- **修复后**：
  - 新增 `MediaStoreAudioQueryPort.kt`：`MediaStoreAudioQueryOutcome` 区分 `Rows` / `AccessDenied` / `QueryReturnedNull`；`MediaStoreAudioQueryExecutor` 把查询阶段与 Cursor 遍历阶段的 `SecurityException` 统一转为 `AccessDenied`；`null` Cursor 转为 `QueryReturnedNull`；正常空 Cursor 才是 `Rows(emptyList())`。
  - 新增 `IndexedLocalMusicStore.kt` 与 `LocalMusicIndexSyncCoordinator.kt`：把「是否可写索引」与 SQLite 写入边界集中到可注入协调器；`AccessDenied` / `QueryReturnedNull` 时直接返回既有索引，不更新 fingerprint、`initialized` 与目录；扫描取消不写库。
  - `AndroidIndexedLocalMusicRepository` 删除吞异常函数，改为委托协调器；新增 `toColumnValues()` 纯列映射以便 JVM 真实 sqlite-jdbc 测试。
- **测试**：`MediaStorePermissionAndIndexSyncTest` 9 项（查询阶段/遍历阶段 `SecurityException` 保留完整索引与 sha256/fileSizeBytes、四种/五种结果区分、权限撤销后保留、重新授权自动恢复扫描、正常空库可保存、取消扫描不写半成品、封面查询失败不影响歌曲索引）。

## 2. 备份规则排除项写错缓存文件名（K6.17-D）

- **修复前**：`provider_http_cache` 实际是 `filesDir/provider_http_cache.json`，不是 SharedPreferences；排除规则无法命中。
- **修复后**：`full_backup_content.xml` 与 `data_extraction_rules.xml` 均改为 `<exclude domain="file" path="provider_http_cache.json" />`，云备份与设备迁移双分支都排除；`ReleaseConfigurationAuditTest.manifestReferencesBackupRulesAndBackupRulesExcludeCredentials` 校验。
- **同时新增**：Manifest `android:fullBackupContent`、`android:dataExtractionRules` 引用；排除加密登录凭据 `provider_credentials_v2.xml`、播放队列/恢复状态与更新状态。

## 3. 含凭据的 URL 被明文写入日志（K6.17-D2）

- **修复前**：Subsonic/Navidrome URL 的 `u/t(token)/s(salt)/p` 查询参数与 Internet Archive 签名下载 URL 的查询参数被 `AppLogger` 原样输出。
- **修复后**：新增 `lossless/SensitiveUrlLog.kt`，只保留 `scheme://host[:port]/path`（路径截断 120 字符，非法 URL 返回 `<invalid-url>`）；`FlacHttpTransport.kt`、`InternetArchiveClient.kt`、`LosslessEnhancer.kt` 共 8 处日志改为脱敏输出。
- **测试**：`SensitiveUrlLogTest` 5 项（token/salt 移除、签名参数移除、userinfo 移除、fragment 与超长路径截断、非法 URL 不回显原文）。

## 4. 版本号不可复现与缺少显式覆盖（K6.17-C1）

- **修复前**：`versionName` 使用 `git describe --dirty`，同一提交在有未提交改动时产生 `364543f-dirty` 之类不同版本号；无 `FUO_VERSION_NAME` / `FUO_VERSION_CODE` 显式覆盖。
- **修复后**：移除 `--dirty`；优先级为 `FUO_VERSION_NAME` → CI tag 校验（3/4 段数字）→ 已提交 Git 描述 → `0.1.0`；`versionCode` 支持 `FUO_VERSION_CODE`，默认仍按 master 基线提交计数并保证正数。Debug 合并清单验证 `versionName="364543f"`（无 `-dirty`）、`versionCode=98`。
- **测试**：`ReleaseConfigurationAuditTest` 2 项版本策略断言。

## 5. 音频权限被永久拒绝后「授权」按钮无响应（K6.17-G）

- **修复前**：`onRequestAudioPermission` 始终调用系统权限弹窗；用户勾选「不再询问」后再次点击无任何反馈，无法进入系统设置恢复。
- **修复后**：`MainActivity` 记录 `audioPermissionDenied`；再次请求时若已拒绝且 `shouldShowRequestPermissionRationale` 全为 false，则跳转 `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` 应用详情页；从系统设置授权返回时 `ON_RESUME` 清除拒绝标记并自动恢复本地音乐扫描。
- **测试**：`PermissionRecoveryContractTest` 1 项。

## 6. 发布配置约束固化（K6.17-I）

- 新增 `ReleaseConfigurationAuditTest` 9 项：版本策略、R8/资源压缩、缺签名不回退 Debug 签名、源码权限集合精确等于审计集合、每项权限均有产品功能证据、备份规则排除敏感文件、网络安全配置不信任用户 CA、不开启 debuggable/全局明文开关。
- 新增 `DataUpgradeSafetyTest` 3 项：生产迁移代码无 `DROP TABLE`、本地数据库文件名/版本稳定、设置恢复保留「主快照 → 备份 → 旧版 SharedPreferences」三级回退与凭据加密迁移。
