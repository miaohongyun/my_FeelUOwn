# K6.18 下载完整落盘与离线播放

## 1. 目标与范围

任务 F 要求：在真机使用明确允许下载的合法曲目，验证下载任务创建、中断/恢复/完成、文件存在与 SHA-256、MIME 与解码、离线播放、重启后播放、删除任务保留文件、存储不足恢复；并保持下载许可门禁：`UNKNOWN` 默认拒绝，不得为了验收放宽。

**结论先行：无真机、无明确允许下载的合法曲目（0 条）；任务 F 的全部真机用例 BLOCKED/NOT_RUN。下载许可门禁的自动化测试通过（UNKNOWN 默认拒绝），本阶段未修改任何许可逻辑。**

## 2. 下载许可门禁（自动化 PASS）

| 检查项 | 结论 | 依据 |
| --- | --- | --- |
| 下载许可由 `evaluateDownloadPermission()` 统一决策 | 通过 | `core/model/TrackLicense.kt` 唯一权威函数；`RepositoryContracts.downloadAuthorization` 默认委托 |
| UNKNOWN 许可默认拒绝 | 通过 | 无结构化许可/未知状态返回 `allowed=false`；`TrackLicenseTest` 含 `unknownLicenseIsDeniedByDefault`、`k5dUnknownStatusIsDenied` 等 |
| 播放许可 ≠ 下载许可 | 通过 | `evaluateDownloadPermission` 刻意不读取 `playLicense`；`playableDoesNotImplyDownloadable` |
| 本阶段是否放宽门禁 | 否 | 未修改产品代码；自动化回归通过 |

说明：上述为 JVM 逻辑测试，不替代真实下载与离线播放验收。

## 3. 真机下载与离线用例结果

| 用例 | 要求 | 状态 | 说明 |
| --- | --- | --- | --- |
| F1-01 选择明确允许下载的合法曲目并创建下载任务 | 成功创建 | **BLOCKED** | 无真机；无明确允许下载的合法曲目 |
| F1-02 下载中断（断网/切后台/杀进程） | 状态可恢复 | **BLOCKED** | 无真机与受控网络 |
| F1-03 下载恢复与完成 | 完整落盘 | **BLOCKED** | 无真机 |
| F1-04 下载文件存在且大小合理 | 文件存在 | **BLOCKED** | 无真机 |
| F1-05 文件 SHA-256 与源一致（或服务端校验值一致） | 一致 | **BLOCKED** | 无真机与可下载曲目 |
| F1-06 MIME 类型正确 | `audio/*` 等 | **BLOCKED** | 无真机 |
| F1-07 下载文件可被播放器真实解码 | 解码成功 | **BLOCKED** | 无真机 |
| F1-08 飞行模式/断网下离线播放已下载歌曲 | 真实出声 | **BLOCKED** | 无真机 |
| F1-09 重启手机后离线播放已下载歌曲 | 真实出声 | **BLOCKED** | 无真机 |
| F1-10 删除下载任务后保留已下载文件 | 文件仍在 | **BLOCKED** | 无真机 |
| F1-11 存储不足时失败提示与恢复（清理后重试） | 可恢复 | **BLOCKED** | 无真机 |
| F1-12 下载任务在通知栏的进度与取消 | 正常 | **BLOCKED** | 无真机 |
| F1-13 取消/失败任务不留下损坏文件 | 无残留 | **BLOCKED** | 无真机 |
| F1-14 UNKNOWN 许可曲目无法下载 | 被拒绝 | **BLOCKED**（逻辑 PASS） | 无真机交互；逻辑测试通过 |

## 4. 已有相关自动化基础（逻辑层）

- `TrackLicenseTest` 等许可测试（`allTests` 内）覆盖 UNKNOWN 拒绝、播放/下载许可分离；
- `feature/download` 模块 5 项测试（desktopTest 与 androidHostTest 各 5 项）覆盖下载状态逻辑；
- `DownloadFileSupport` 的 NIO/降级移动逻辑在 K6.17 完成 API 24 兼容修复；
- K6.17 备份规则排除了 `downloads.json`、`download_tasks.json`、`download_resume.json` 等队列/恢复状态（不随云备份恢复）。

以上均不构成真实下载落盘、SHA-256 校验、真实离线播放或重启后播放的证据。

## 5. 结论

| 项目 | 状态 |
| --- | --- |
| 下载许可门禁（UNKNOWN 默认拒绝） | **PASS**（自动化逻辑层，未放宽） |
| 真机下载任务创建/中断/恢复/完成 | **BLOCKED** |
| 文件存在/SHA-256/MIME/解码校验 | **BLOCKED** |
| 离线播放/重启后播放 | **BLOCKED** |
| 删除任务保留文件/存储不足恢复 | **BLOCKED** |
| 下载与离线验收 | **BLOCKED** |

解除阻塞需要：连接真机、提供明确允许下载的合法测试曲目与可校验的源文件校验值、提供中国大陆网络环境，并准备存储不足测试条件。
