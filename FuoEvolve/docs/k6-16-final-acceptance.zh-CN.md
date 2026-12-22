# K6.16 最终验收报告

## 1. 阶段性质与基线

K6.16《Android 产品完整性、数据安全与交互体验收口》在 K6.15 已打通的搜索、播放、下载、本地音乐与歌单生产链基础上，消除已发现的缺陷与未完成体验，**不重复建设功能、不新增第三方 Provider、不增加音乐来源、不做平台商务合作、不联系原创音乐人、不修改 master**。

- 工作分支：`work/android-community-discovery`
- K6.15 基线 HEAD：`ccbee2852a706b4e3c6fe7b8558b99784886f744`
- master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未改动、未合并、未推送）
- 本阶段先审计现有代码再决定修改，每个缺陷均有测试或复现依据，未通过删除测试掩盖问题，未删除用户文件与已有歌单。

## 2. 工程 GO 条件逐条核对

| # | 条件 | 状态 | 依据 |
| --- | --- | --- | --- |
| 1 | K6.15 功能无回归 | 通过 | `allTests` 3,640 testcase 0 失败；`ciArchitectureCheck ciAndroidTest` 通过 |
| 2 | 损坏索引不覆盖旧备份 | 通过 | `DownloadFileSupport.backupCorrupt` 唯一命名 + `DownloadFileSupportTest` 19 项 |
| 3 | ID3 异常头部不破坏原始音频 | 通过 | `id3v2TagLength` 严格校验 + 超长/非法 synchsafe/footer 测试 |
| 4 | 文件替换失败不先删唯一原文件 | 通过 | `replaceFile` ATOMIC_MOVE→REPLACE_EXISTING→备份恢复 |
| 5 | 数据库旧版本升级安全 | 通过 | 移除两处 `DROP TABLE`，`LocalMusicMigrationTest` 14 项真实 sqlite-jdbc 迁移 |
| 6 | MediaStore 权限变化后可恢复扫描 | 通过 | 权限拒绝保留既有索引、`LocalMusicIndexSyncPolicyTest` 10 项 |
| 7 | 收藏入口与歌单收藏状态一致 | 通过 | `FavoriteCatalog` 类型契约 + `FavoriteCatalogTest` 7 项 + 首页联动 |
| 8 | 搜索历史和页面状态恢复正确 | 通过 | `SearchHistoryPolicyTest` 9 项 + `clear()` 取消挂起请求测试 + `rememberSaveable` |
| 9 | 播放错误恢复不无限重试、不错误切歌 | 通过 | 本地/下载不切在线、短试听拒绝、文案脱敏；`CrossProviderPlaybackFailoverTest` 17 项 |
| 10 | 下载记录与文件实体保持一致 | 通过 | `OfflineAssetReconciliation` 双向对账 + `OfflineAssetReconciliationTest` 10 项 |
| 11 | 搜索合并性能改善、身份识别准确率不下降 | 通过 | 600 候选 3095ms→495ms；1000 候选 262ms；身份门禁测试全通过 |
| 12 | Android 测试和构建通过 | 通过 | `android-unit-tests`、`android-debug-build`、`static-checks`、`all-tests` 全通过 |
| 13 | 交付报告与证据完整 | 通过 | 10 份报告 + `docs/evidence/k6-16/` 24 项含 SHA-256 manifest |
| 14 | 工作分支已推送且工作区 clean | 见提交记录 | 推送工作分支，不推 master |

## 3. 缺陷修复总览

完整前后差异见 `docs/evidence/k6-16/defect-fixes.md`：

- **A 下载文件与索引安全**：损坏索引唯一备份并保留旧备份、ID3v2 头部严格校验、原子替换绝不先删唯一原文件（`DownloadFileSupport`）。
- **B 本地音乐数据库与权限**：SQLite 逐列幂等迁移取代 `DROP TABLE`；MediaStore 权限撤销/扫描取消保留既有索引；索引对账禁止按标题合并（`LocalMusicMigrationSupport`、`LocalMusicIndexSyncPolicy`、`AndroidIndexedLocalMusicRepository`、`AndroidLocalMusicRepository`）。
- **C 收藏体系统一**：`FavoriteCatalog` 明确歌曲/歌单/本地歌单 ID 空间，首页"我的－收藏"联动本地歌单收藏。
- **D 搜索状态恢复**：历史规则纯对象化、滚动位置 `rememberSaveable`、关闭搜索取消挂起请求、加载中不叠加空态。
- **E 播放恢复边界**：本地/下载文件失败不切在线、拒绝短试听冒充完整曲目、异常文案不回显内部异常。
- **F 下载离线一致性**：完成任务与离线资产双向对账，`deleteTask(deleteFile=false)` 保留离线资产关联。
- **G 统一搜索性能**：确定性分桶 + 预计算规范化字段与排序键，身份门禁不降低。
- **H 用户体验收敛**：普通用户文案去技术化（"统一曲库"→"搜索结果/为你找到的歌曲/全部歌曲/正在查找歌曲…"），危险操作确认已审计。

## 4. 验证分层（严格区分）

| 层级 | 结论 | 说明 |
| --- | --- | --- |
| 自动化验证 | 通过 | `allTests` 608 套件 3,640 testcase 0 失败/错误/跳过；Android 单元测试 13 套件通过；静态检查通过 |
| JVM 性能 | 通过 | 600 候选 495ms、1000 候选 262ms，均为桌面 JVM 实测，非真机 |
| Android 构建 | 通过 | Debug APK 35.8 MB 构建成功 |
| iOS 共享代码 | 编译通过、未 link | 按任务书不要求 iOS 完整编译/链接/验收 |
| 真机与网络 | 未做 | 真机、模拟器、adb、设备抓包、设备网络切换、中国大陆网络、完整下载落盘与持续播放均留 K6.18 |

## 5. 曲库状态与工程状态分开判断

- **工程 GO**：K6.16 全部 14 项工程 GO 条件满足，Android 应用数据可靠性、操作连贯性与异常可恢复性较 K6.15 有实质改善，且无回归。
- **曲库 PARTIAL**：本阶段不新增歌曲/Provider，现代中文流行真实可播放覆盖仍为 0（版权准入收紧后的已知状态），墨澜（`molan`）仍 `NOT_IMPLEMENTED`。工程 GO **不代表**曲库 GO。

## 6. 交付物清单

- 报告：`docs/k6-16-download-file-safety.zh-CN.md`、`k6-16-local-database-migration.zh-CN.md`、`k6-16-mediastore-permission-recovery.zh-CN.md`、`k6-16-favorites-integration.zh-CN.md`、`k6-16-search-state-restoration.zh-CN.md`、`k6-16-playback-recovery-hardening.zh-CN.md`、`k6-16-offline-data-consistency.zh-CN.md`、`k6-16-search-performance.zh-CN.md`、`k6-16-test-build-report.zh-CN.md`、`k6-16-final-acceptance.zh-CN.md`（共 10 份）。
- 证据：`docs/evidence/k6-16/` 含 4 份最终执行日志、1 份静态检查日志、9 份关键测试 XML、修复差异表、性能实测数据与 `manifest.json`（SHA-256 清单）。
- 脚本：`scripts/k6-16-acceptance.sh`、`scripts/k6-16-acceptance-grouped.sh`、`scripts/k6-16-test-jvm.init.gradle.kts`、`scripts/k6-16-write-manifest.py`。

## 7. 后续专项（K6.18）

真机安装与持续播放、中国大陆 Wi-Fi/移动数据直连、设备网络切换、完整曲目下载落盘与离线播放、App 重启与异常恢复的实机验证，统一留到 13 个目标全部完成、生产配置完成后的最终专项。
