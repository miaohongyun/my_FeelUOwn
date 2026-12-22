# K6.17 最终验收报告

## 1. 阶段性质与基线

K6.17《Android 发布准备、权限安全修复与最终质量收口》在 K6.16 工程收口基础上，修复 P0 权限异常吞噬缺陷，完成 Release 构建/签名准备、版本管理、权限与隐私审计、网络与后台检查、发布包静态回归与安装体验说明。**本阶段不新增 Provider、不新增音源、不联系原创作者、不开展平台商务合作、不修改 master。**

- 工作分支：`work/android-community-discovery`
- 基线 HEAD：`364543f74948a3b47054da70d0f0cce60681db21`
- master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未改动、未合并、未推送）
- 交付提交：`ab2cd5b80d03ec9d48116679d57d05ff23436625`（代码、测试、9 份报告与证据；随后一次提交仅回填本 SHA 与刷新 SHA-256 清单）
- 推送范围：仅 `work/android-community-discovery`，不推送 master

## 2. 任务完成情况（A–J）

| 任务 | 内容 | 状态 | 依据 |
| --- | --- | --- | --- |
| A（P0） | MediaStore 权限异常吞噬修复 + 可注入端口 + 生产路径测试 | 完成 | `MediaStoreAudioQueryPort.kt`、`IndexedLocalMusicStore.kt`、`LocalMusicIndexSyncCoordinator.kt`；9 项真实 SQLite 测试 |
| B | Release 构建与签名准备 | 完成（签名 BLOCKED） | `androidApp/build.gradle.kts`；Release unsigned APK 构建成功；`apksigner verify` 确认未签名 |
| C | 安装升级与版本管理 | 完成 | 移除 `--dirty`、`FUO_VERSION_NAME`/`FUO_VERSION_CODE`、CI tag 校验；版本策略与升级兼容测试 |
| D | 权限与隐私审计 | 完成 | 17 项权限逐项核对、备份排除规则、`SensitiveUrlLog` 8 处日志脱敏 + 5 项测试 |
| E | 网络与后台运行检查 | 完成（静态/配置） | NetworkSecurityConfig 审计、前台服务/通知拒绝/WorkManager 约束审计；真机 NOT_RUN |
| F | 发布包关键功能回归 | 清单完成，真机 NOT_RUN | 16 项清单，自动化/静态证据列明，Release 真机全部 NOT_RUN |
| G | 安装包发布体验 | 完成（文档 + 权限恢复改进） | 安装/升级/卸载说明、权限说明、无网络/空态、关于页、已知问题；永久拒绝权限跳系统设置 |
| H | 最终安全与架构检查 | 通过（逐条见第 4 节） | 代码/测试/配置审计 |
| I | 自动化验证 | 通过 | `allTests`、`testDebugUnitTest`、`assembleDebug`、`assembleRelease`、`ciArchitectureCheck`、`ciAndroidTest`、`lintDebug`、R8 检查 |
| J | 报告与证据 | 完成 | 9 份 `docs/k6-17-*.zh-CN.md` + `docs/evidence/k6-17/`（含 `manifest.json`） |

## 3. 最终状态表（严格区分）

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| 工程与自动化测试 | **GO** | 3,651 testcase 0 失败/错误/跳过；Android Lint 0 error / 42 warning；静态检查通过 |
| Debug APK | **BUILD_PASS** | 35.9 MiB，versionCode 98 / versionName `364543f`，Debug 签名 |
| Release APK | **BUILD_PASS** | 9.94 MiB，R8 + 资源压缩，ABI arm64-v8a/x86_64，**unsigned** |
| 正式签名 | **BLOCKED** | 环境无 `FUO_SIGNING_*`、仓库无 keystore；按设计不回退 Debug 签名 |
| Release 真机回归（16 项） | **NOT_RUN** | 未在真机/模拟器安装运行 Release 包，不以 Debug 或 JVM 结果替代 |
| 中国大陆家庭网络验收 | **NOT_RUN** | 未做设备 Wi-Fi/移动数据直连、弱网、切换验收 |
| 中文现代流行曲库 | **PARTIAL** | 本阶段不新增曲库；现代中文流行真实可播放仍为 0，墨澜 `NOT_IMPLEMENTED` |

**工程 GO 不代表曲库 GO，也不代表可以正式分发。** 正式发布前仍必须：提供发布 keystore 完成签名、在真机完成 16 项 Release 回归、完成中国大陆网络验收。

## 4. 最终安全与架构检查（H）逐条核对

| 检查项 | 结论 | 依据 |
| --- | --- | --- |
| 下载许可由 `evaluateDownloadPermission()` 统一决策 | 通过 | `core/model/TrackLicense.kt` 唯一权威函数；`RepositoryContracts.downloadAuthorization` 默认委托它 |
| UNKNOWN 许可默认拒绝 | 通过 | 无结构化许可/未知状态返回 `allowed=false`；`TrackLicenseTest` 含 `unknownLicenseIsDeniedByDefault`、`k5dUnknownStatusIsDenied` 等 |
| 播放许可与下载许可分离 | 通过 | `evaluateDownloadPermission` 刻意不读取 `playLicense`；`TrackLicenseTest.playableDoesNotImplyDownloadable` |
| FLAC 扩展名 ≠ 无损母带 | 通过 | `QualityEvidence` 要求非声明式验证 + 母带来源 + 无有损转码链；`QualityEvidenceSamplesTest`、`AudioFileQualityParserTest` |
| HTTP 200/206 ≠ 真实播放成功 | 通过 | 真实播放验收仍以设备实际出声为准；本阶段未把 Range/200/206 或 ffmpeg 解码写成播放成功 |
| 播放器状态 ≠ 真实听到声音 | 通过 | 最终验收明确 Release 真机 NOT_RUN；未用播放器状态替代听感验收 |
| 不自动切换用户已关闭 Provider | 通过 | `providerSelectionUserControlled` / `userDisabledProviderIds` 持久化；显式关闭不回补、全关保持全关；K6.2.3/K6.2.3.1/K6.15 测试 |
| 本地/下载文件失败不切在线 | 通过 | `CrossProviderPlaybackFailoverTest` 17 项（K6.16） |
| 用户本地文件不因索引异常被删 | 通过 | 本次 P0 修复：`AccessDenied`/`QueryReturnedNull` 保留索引；不删除任何用户音频文件 |
| 日志脱敏不回归 | 通过 | `SensitiveUrlLog` + 8 处替换 + 5 项测试；URL query/fragment/userinfo 不输出 |
| Release 不带测试凭据/调试密钥 | 通过 | 仓库无 keystore；`BuildConfig` 无自定义密钥字段；Manifest 无 `debuggable`；Release unsigned 且不回退 Debug 签名 |
| 不修改 master | 通过 | master 基线 `fc05530c...` 未动；仅工作分支提交 |

## 5. 验证分层

| 层级 | 结论 | 说明 |
| --- | --- | --- |
| 自动化测试 | 通过 | `allTests` 590 套件 3,534 testcase；Android 18 类 117 testcase；合计 3,651，0 失败/错误/跳过 |
| Android Lint | 通过 | 修复 11 个 API 兼容/opt-in 错误后 0 error / 42 warning |
| Android 构建 | 通过 | Debug 35.9 MiB；Release unsigned 9.94 MiB；R8 关键类保留 |
| 静态检查 | 通过 | `ciArchitectureCheck ciAndroidTest` BUILD SUCCESSFUL |
| Release 真机 | 未做 | NOT_RUN，留 K6.18 |
| 中国大陆网络 | 未做 | NOT_RUN，留 K6.18 |
| 正式签名 | 阻塞 | BLOCKED，需发布密钥 |

## 6. 已知问题与风险

1. Release 包未签名（BLOCKED），不可直接分发；
2. `network_security_config.xml` 全局 `cleartextTrafficPermitted="true"` 为兼容局域网自建曲库保留，已作为已知问题记录；未关闭 TLS、未新增放宽域名；
3. 现代中文流行曲库真实可播放仍为 0，墨澜 `NOT_IMPLEMENTED`；
4. Release 真机 16 项回归、真机权限撤销/恢复、通知拒绝、后台保活、升级覆盖安装均未执行；
5. iOS 仅共享代码编译通过未 link；桌面端未构建（本机无 JDK 25 toolchain，K6.13 已知）；
6. Android Lint 仍有 42 条 warning（非阻断，已分类记录）。

## 7. 交付物清单

- 报告（9 份）：`docs/k6-17-permission-security.zh-CN.md`、`k6-17-release-build.zh-CN.md`、`k6-17-signing-version.zh-CN.md`、`k6-17-privacy-permissions.zh-CN.md`、`k6-17-upgrade-compatibility.zh-CN.md`、`k6-17-network-background.zh-CN.md`、`k6-17-release-regression.zh-CN.md`、`k6-17-test-build-report.zh-CN.md`、`k6-17-final-acceptance.zh-CN.md`。
- 证据：`docs/evidence/k6-17/` 含全量测试日志与汇总、Android 单元测试日志/汇总/关键 XML、Debug/Release 构建日志、Lint 日志与报告、R8 检查、Manifest 审计、版本与签名检查、APK SHA-256、缺陷修复前后对照、`manifest.json`（SHA-256 清单）。
- 脚本：`scripts/k6-17-acceptance.sh`、`scripts/k6-17-write-manifest.py`（测试 JVM init 脚本沿用 `scripts/k6-16-test-jvm.init.gradle.kts`）。
- 未提交任何 keystore、密码或 `local.properties`。

## 8. 后续专项

- **K6.18**：13 个目标全部完成、生产配置完成后的真机专项——Release 签名包安装、覆盖升级、16 项运行时回归、权限撤销/恢复、通知拒绝、后台播放、中国大陆 Wi-Fi/移动数据直连与切换、完整曲目下载落盘与离线播放。
- **K6.19**：商业曲库与授权合作（另行推进，不因工程 GO 自动完成）。
