# K6.17 安装升级与数据兼容性

## 1. 版本升级单调性

- `versionCode` 默认取 master 基线提交计数（`merge-base HEAD master/origin/master` → `rev-list --count`），沿主干历史单调递增；
- 工作分支提交不会推高发布 versionCode，避免不同分支安装冲突；
- 无 `master`/`origin/master` 引用时回退 `HEAD` 提交计数（本次本地环境为 98），仍随提交递增；
- 支持 `FUO_VERSION_CODE` 显式覆盖，发布渠道可强制保证新版本大于旧版本；
- `versionName` 不再使用 `--dirty`，支持 `FUO_VERSION_NAME` 与 CI tag（3/4 段数字）校验；
- 验证：`ReleaseConfigurationAuditTest.versionNameDoesNotDependOnUncommittedWorkingTree`、`versionCodeSupportsExplicitOverrideAndNeverFallsBackToZero` 通过。

## 2. 数据兼容性设计

| 数据 | 存储 | 升级兼容机制 | 自动化测试 |
| --- | --- | --- | --- |
| 本地音乐索引 | `local_music_index_v3.db`（version 3） | `LocalMusicMigration.ensureSchema` 逐列幂等迁移，禁止 `DROP TABLE`；旧行保留、缺失列补齐、部分失败回滚 | `LocalMusicMigrationTest` 14 项（真实 sqlite-jdbc） |
| 旧本地音乐库 | `local_music.db`（version 3） | 同上，保留歌词与元数据 | `LocalMusicMigrationTest` |
| 应用设置 | DataStore 快照 + 备份 + 旧版 SharedPreferences | 主快照损坏先 `preserveCorrupted()`，再尝试备份，再回退旧版设置；旧存储为空不误判为恢复成功；provider 选择意图保留 | `AppSettingsRepositoryTest`（shared，20 项） |
| 登录凭据 | `provider_credentials_v2`（AES-GCM + Keystore） | 旧 Cookie/Header 输入由 `migrateLegacyIfNeeded()` 迁移；新凭据不进入系统备份 | `DataUpgradeSafetyTest.settingsRecoveryKeepsPrimaryBackupAndLegacyFallback` |
| 下载索引/任务/续传 | `downloads.json`、`download_tasks.json`、`download_resume.json` | 损坏索引唯一命名备份且不覆盖旧备份；原子替换失败可恢复；ID3 异常不破坏原文件 | `DownloadFileSupportTest` 19 项 |
| 离线资产 | `offline_assets` + 文件 | 任务与资产双向对账；删除任务默认保留文件语义明确 | `OfflineAssetReconciliationTest` 10 项 |
| 本地音乐权限状态 | 索引元数据 | 权限撤销/查询异常保留索引；重新授权自动重新扫描 | `MediaStorePermissionAndIndexSyncTest` 9 项、`LocalMusicIndexSyncPolicyTest` 10 项 |

`DataUpgradeSafetyTest`（3 项）额外做静态守卫：

1. 生产迁移代码不得出现 `DROP TABLE`；
2. 数据库文件名与版本保持稳定（`local_music_index_v3.db` v3、`local_music.db` v3）；
3. 设置恢复链路保留 `readBackup()` / `legacyLoader` / `preserveCorrupted()` / `hasLegacySettings()`，凭据保留 `migrateLegacyIfNeeded` 与 `AndroidKeyStore`。

## 3. 升级场景核对

| 场景 | 结果 | 依据 |
| --- | --- | --- |
| 全新安装首次启动 | 通过（自动化） | 设置默认值、Onboarding 3 页、空数据库建表 `LocalMusicMigrationTest.emptyDatabaseCreatesAllTablesAndIndexes` |
| 旧版本数据库升级 | 通过（JVM 真实 SQLite） | `LocalMusicMigrationTest.indexedV1/V2Upgrade...`、`legacyV1/V2Upgrade...`、`allThreeIndexedStructuralVersionsPreserveData` |
| 升级中断/迁移失败 | 通过（JVM 真实 SQLite） | `partialMigrationFailureRollsBackAndKeepsOriginalRows`、`repeatedFailureStillAllowsLaterSuccessfulMigration` |
| 旧版设置迁移 | 通过（shared 测试） | `AppSettingsRepositoryTest.legacySettingsMigrateOnceAndDiscardLoginDrafts`、`upgradingUserGetsJamendoEnabledAutomaticallyOnce`、`customSnapshotNeverGetsJamendoAutomatically` |
| 设置快照损坏 | 通过（shared 测试） | `corruptedPayloadRecoversFromValidBackup...`、`corruptedPayloadRecoversFromLegacySettings...`、`corruptedBackupFallsBackToLegacySettings` |
| 下载索引损坏 | 通过 | `DownloadFileSupportTest` 19 项（唯一备份、原子替换、ID3 流式处理） |
| 升级过程中权限被撤销 | 通过（JVM 真实 SQLite） | `MediaStorePermissionAndIndexSyncTest.revokedThenReauthorizedRescansAndRestoresWithoutUserReimport` |
| 真实设备覆盖安装/降级/卸载 | **NOT_RUN** | 留待 K6.18 真机专项（adb install -r、不同签名升级、系统数据迁移） |

## 4. 结论

版本号策略可复现且支持单调递增；数据库、设置、下载索引、离线资产与权限状态均有自动化兼容性测试覆盖，**工程层面升级兼容性通过**。真机安装升级、签名一致性升级、系统备份恢复未执行，明确标记 NOT_RUN。
