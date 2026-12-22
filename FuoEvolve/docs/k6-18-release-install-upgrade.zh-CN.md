# K6.18 Release 签名包安装、首次启动与覆盖升级

## 1. 目标与范围

任务 B 要求：使用 Release 签名包在真机完成安装、首次启动、权限说明、从 K6.17 覆盖升级（保留用户数据）以及升级异常场景验证。

**结论先行：签名 Release 包已构建成功并通过 `apksigner verify`；在 API 37 模拟器完成补充冒烟（安装成功、冷启动 5.097s、首屏正常、无崩溃）。真机安装、首次启动权限说明、K6.17→K6.18 覆盖升级与升级异常全部 BLOCKED/NOT_RUN，原因是无真机且不存在与测试签名一致的 K6.17 基线包。**

## 2. 签名 Release 包构建（已完成）

- 构建命令：`:androidApp:assembleRelease`，通过 `FUO_SIGNING_STORE_FILE` / `FUO_SIGNING_STORE_PASSWORD` / `FUO_SIGNING_KEY_ALIAS` / `FUO_SIGNING_KEY_PASSWORD` 四要素环境变量注入仓库外测试签名（具体值不写入仓库/日志）；
- 构建结果：BUILD SUCCESSFUL（629 tasks），日志 `docs/evidence/k6-18/release-signed-build.log`；
- 产物：`androidApp/build/outputs/apk/release/androidApp-release.apk`

| 检查项 | 结果 |
| --- | --- |
| 包名 | `org.feeluown.mobile` |
| versionCode / versionName | 100 / `8959b67` |
| minSdk / targetSdk / compileSdk | 24 / 35 / 37 |
| 大小 | 10,440,610 bytes（约 9.96 MiB） |
| SHA-256 | `43b8990435bc1c891c4c4a334564a7c658bfcf2dc2064f759dcc01a8eb9cac3b` |
| `apksigner verify` | **Verifies**（V2 scheme 通过；v1/v3/v3.1/v3.2/v4 未使用） |
| 签名证书 | `CN=FuoEvolve K6.18 Test, OU=Local Test, O=FuoEvolve, L=Local, ST=Local, C=CN` |
| 证书 SHA-256 | `e31e2f1c3412bba422b02aa3a89defac60904a68e141ee60d2579e13d26b1f9a` |
| debuggable | false |
| ABI | arm64-v8a、x86_64 |
| R8 关键类保留 | `MediaSessionService`、`ExoPlayer`、`kotlinx.serialization`、`lyricon`、`FuoPlaybackService` 均保留 |

签名 keystore 位于 `~/.fuo-signing/k6-18-test.jks`（仓库外），密码仅在本地属性文件；**未提交任何 keystore 或密码**。该签名是测试签名，不是正式发布签名。

证据：`docs/evidence/k6-18/release-signed-build.log`、`signed-apk-info.txt`。

## 3. 真机安装与首次启动（BLOCKED）

| 用例 | 状态 | 说明 |
| --- | --- | --- |
| B1-01 真机安装签名 Release 包 | **BLOCKED** | `adb devices -l` 为空，无真机连接 |
| B1-02 首次启动与权限说明 | **BLOCKED** | 无真机；无法验证首次启动权限引导文案、存储/通知权限请求时机与拒绝后的表现 |
| B1-03 安装后桌面图标/应用信息/版本号 | **BLOCKED** | 无真机 |
| B1-04 无网络首次启动 | **BLOCKED** | 无真机 |

## 4. 模拟器补充冒烟（不计入真机验收）

在 Android Emulator `Medium_Phone`（Android 17 / API 37，x86_64，2GB RAM）上执行：

| 步骤 | 结果 |
| --- | --- |
| `adb install -r androidApp-release.apk` | Success |
| `pm dump` 包信息 | versionCode=100 versionName=8959b67 minSdk=24 targetSdk=35 primaryCpuAbi=x86_64 |
| `am start -W -n org.feeluown.mobile/.MainActivity` | Status: ok；LaunchState: COLD；TotalTime: 5097ms |
| 启动后进程 | pid 3357 存在 |
| 崩溃检查 | `logcat -b crash` 无记录；无 FATAL EXCEPTION/AndroidRuntime |
| 当前焦点 | `org.feeluown.mobile/org.feeluown.mobile.MainActivity` |
| 首屏 UI 文本 | 「选择音乐来源」「选择希望 FuoEvolve 使用的音乐服务，之后仍可在音源管理中修改。」 |
| 截图/层级 | `emulator-launch.png`、`emulator-launch-ui.xml` |

边界：模拟器没有真实音频输出与真实厂商系统，不能验证听音、后台保活、厂商省电、通知栏媒体控件、蓝牙/耳机、真实网络与权限恢复；以上仅证明签名 Release 包可安装、可冷启动、首屏正常渲染且未崩溃，**不构成任务 B 的真机验收**。

证据：`docs/evidence/k6-18/emulator-smoke.txt`、`emulator-boot.log`、`emulator-launch.png`、`emulator-launch-ui.xml`。

## 5. K6.17 → K6.18 覆盖升级（BLOCKED）

| 用例 | 状态 | 说明 |
| --- | --- | --- |
| B2-01 覆盖安装并保留用户数据 | **BLOCKED** | 无真机；且 K6.17 交付包为 unsigned APK，无法安装为旧版本；本轮测试 keystore 为新生成，没有同签名旧版本包 |
| B2-02 覆盖升级后本地音乐索引/歌单/播放队列/设置保留 | **BLOCKED** | 同上 |
| B2-03 签名不一致时拒绝安装提示 | **BLOCKED** | 无真机 |
| B2-04 版本降级/升级中断/升级后崩溃恢复 | **NOT_RUN** | 无真机与基线包 |

说明：`DataUpgradeSafetyTest`（3 项）与 `ReleaseConfigurationAuditTest` 等 JVM 自动化测试通过，仅覆盖数据库/偏好升级逻辑与发布配置静态约束，不能替代真机覆盖安装与数据保留验收。

## 6. 结论

| 项目 | 状态 | 依据 |
| --- | --- | --- |
| 测试签名 Release 包构建 | **PASS** | BUILD SUCCESSFUL；`apksigner verify` = Verifies；debuggable=false |
| 模拟器补充冒烟 | **PASS（补充）** | 安装成功、冷启动 5.097s、首屏正常、无崩溃 |
| 真机安装与首次启动 | **BLOCKED** | 无真机 |
| K6.17→K6.18 覆盖升级 | **BLOCKED** | 无真机、无同签名 K6.17 基线包 |
| 升级异常场景 | **NOT_RUN** | 同上 |

解除阻塞需要：连接真机，并提供与 K6.18 测试签名一致的 K6.17 基线包（或允许用同一测试 keystore 重签 K6.17 基线包）。
