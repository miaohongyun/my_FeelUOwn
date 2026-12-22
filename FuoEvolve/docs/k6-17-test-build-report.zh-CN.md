# K6.17 自动化测试、构建与 Lint 验证报告

## 1. 验证范围与边界

本报告只覆盖自动化测试、Android Debug/Release 构建、R8 检查、静态检查与 Android Lint，**不代表 Android 真机、模拟器、adb、设备抓包、设备网络切换或中国大陆网络验收**。真机安装、Release 运行时回归与网络专项按任务书留待 K6.18。所有结论来自本机真实执行日志与 JUnit XML，证据位于 `docs/evidence/k6-17/`，SHA-256 清单见同目录 `manifest.json`。

## 2. 自动化验证结果

| 项目 | 命令 | 结果 | 证据 |
| --- | --- | --- | --- |
| 全量测试 | `allTests` | BUILD SUCCESSFUL（616 tasks，54 executed / 562 up-to-date） | `all-tests.log` |
| Android 单元测试 | `:androidApp:testDebugUnitTest` | BUILD SUCCESSFUL（18 个测试类，117 testcase，0 失败/错误/跳过） | `android-unit-tests.log`、`android-unit-tests-summary.txt` |
| Android Debug APK | `:androidApp:assembleDebug` | BUILD SUCCESSFUL，35.9 MiB，SHA-256 `f4d727...8353` | `android-debug-build.log` |
| Android Release APK | `:androidApp:assembleRelease` | BUILD SUCCESSFUL（R8 + 资源压缩），9.94 MiB，unsigned，SHA-256 `337b3f...3284` | `android-release-build.log` |
| 架构/边界静态检查 | `ciArchitectureCheck ciAndroidTest` | BUILD SUCCESSFUL（301 tasks） | `static-checks.log` |
| Android Lint | `:androidApp:lintDebug` | BUILD SUCCESSFUL，**0 errors / 42 warnings** | `android-lint.log`、`android-lint-report.txt` |

测试结果 XML 汇总：

- `allTests`（不含 androidApp）：590 个测试套件、3,534 个 testcase，0 失败 / 0 错误 / 0 跳过；
- Android 单元测试：18 个测试类、117 个 testcase，0 失败 / 0 错误 / 0 跳过；
- 合计：608 个套件、3,651 个 testcase，0 失败 / 0 错误 / 0 跳过（详见 `all-tests-summary.txt`、`android-unit-tests-summary.txt`）。

## 3. K6.17 新增测试

| 模块 | 测试类 | 用例数 | 覆盖 |
| --- | --- | ---: | --- |
| androidApp | `MediaStorePermissionAndIndexSyncTest` | 9 | 查询/遍历 `SecurityException` 转 `AccessDenied` 并保留完整索引、`null` Cursor 保留索引、权限撤销后重新授权恢复、正常空库保存、取消扫描不写库、封面查询失败隔离 |
| androidApp | `SensitiveUrlLogTest` | 5 | Subsonic token/salt、IA 签名参数、userinfo、fragment/超长路径、非法 URL 不回显 |
| androidApp | `ReleaseConfigurationAuditTest` | 9 | 版本号可复现与显式覆盖、R8/资源压缩、缺签名不回退 Debug 签名、权限集合精确匹配、权限功能证据、备份排除、网络安全配置、禁止 debuggable |
| androidApp | `DataUpgradeSafetyTest` | 3 | 生产迁移无 `DROP TABLE`、数据库文件名/版本稳定、设置三级恢复与凭据加密迁移 |
| androidApp | `PermissionRecoveryContractTest` | 1 | 永久拒绝音频权限跳系统设置页、返回清除拒绝状态 |
| **合计** | 5 个测试类 | **27** | — |

关键 XML 已复制：`permission-exception-tests.xml`、`sensitive-url-log.xml`、`release-config-audit.xml`、`upgrade-safety.xml`、`permission-recovery.xml`。

## 4. Android Lint 发现与修复

首次 `:androidApp:lintDebug` 发现 **11 errors / 42 warnings**，均为真实的 API 兼容性或 opt-in 问题，已全部修复：

| 位置 | 问题 | 修复 |
| --- | --- | --- |
| `DownloadFileSupport.kt` | `File.toPath` / `Files.move` / `StandardCopyOption` 需要 API 26，minSdk 24 | 将 NIO 调用隔离到 `NioFileMover`，仅在运行时存在 `java.nio.file.Files` 时加载；API 24–25 退化为同目录 `renameTo`，失败仍走备份恢复；保留 JVM 测试的 NIO 路径覆盖 |
| `BoundedJsonRead.kt` | `InputStream.readNBytes` 需要 API 33 | 改为 API 24 兼容的有界循环读取（最多 `MAX_JSON_BYTES + 1` 字节），语义不变 |
| `AndroidLanHttp.kt` | `ByteArrayOutputStream.toString(Charset)` 需要 API 33 | 改为 `String(buffer.toByteArray(), Charsets.ISO_8859_1)` |
| `update/AndroidAppUpdateController.kt` | `MediaStore.Downloads.EXTERNAL_CONTENT_URI` 需要 API 29 | 为 `saveApkToMediaStore` 添加 `@RequiresApi(Build.VERSION_CODES.Q)`（调用点已有 `SDK_INT >= Q` 分支） |
| `ColorOsLiveLyrics.kt` | `MediaMetadata.toBundle()` 为 Media3 `@UnstableApi` | 为 `isColorOsMetadataWithinLimit` 添加 `@OptIn(UnstableApi::class)` |

剩余 42 个 warnings 均为非阻断项，包括：`ApplySharedPref`（为保证落盘同步性刻意使用 `commit()`）、`InlinedApi`（`ACTION_MANAGE_UNKNOWN_APP_SOURCES` 字符串常量，已有多级 fallback）、`OldTargetApi`（targetSdk 35，未在发布前擅自升 targetSdk 以避免行为变更）、`PrivateApi`（BYD 车机反射，`Class.forName` 探测后使用）、`UnusedAttribute`（`enableOnBackInvokedCallback` 供 Android 13+ 使用）、`SelectedPhotoAccess`（Android 14 部分照片访问提示）、`InsecureBaseConfiguration`（局域网自建曲库所需明文，已作为已知问题记录）。

## 5. R8 / Release 检查

- `mapping.txt`、`seeds.txt`、`usage.txt`、`configuration.txt`、`resources.txt` 均生成；
- `MediaSessionService`、`ExoPlayer`、`kotlinx.serialization`、`androidx.sqlite`、Lyricon、`FuoPlaybackService`、`FuoEvolveApplication` 在 `seeds.txt` 中保留；
- Release 构建日志无 R8 错误或 `Missing class` 告警；
- 详见 `docs/k6-17-release-build.zh-CN.md` 与 `r8-check.txt`。

## 6. 本机环境与执行说明

- 本机物理内存 16 GB，可用内存波动约 1.4–3.2 GB；
- 测试与静态检查使用 `-I scripts/k6-16-test-jvm.init.gradle.kts`（测试 JVM 384m + SerialGC）、daemon `-Xmx640m` + SerialGC、`--no-daemon --max-workers=1`、`-Dkotlin.compiler.execution.strategy=in-process`；
- Release R8 使用 `-Xmx1800m -XX:MaxMetaspaceSize=512m` + 默认 G1、不使用 in-process，避免本机 native memory 崩溃（此前 640m/1200m 尝试均 OOM，属环境限制）；
- 所有构建/测试日志为真实执行结果，未修改断言、未删除测试。

## 7. 结论

**工程与自动化测试：GO**。全量测试 3,651 testcase 通过、Android Lint 0 error、Debug/Release 构建成功、静态检查通过。Release 真机运行时回归、正式签名与真机安装升级仍为 NOT_RUN / BLOCKED（见最终验收报告）。
