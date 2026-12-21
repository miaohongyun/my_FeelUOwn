# K6.15 自动化测试与构建报告

执行脚本：`scripts/k6-15-acceptance.sh`；四次调用均 `EXIT=0`。日志在 `docs/evidence/k6-15/`。

## 1. 全量 allTests

- 结果：`BUILD SUCCESSFUL in 12m`，`all-tests exit=0`。
- 汇总 595 个测试 XML：**3,528 次测试执行**（跨 desktop/android/ios 等目标，含同一方法在不同目标重复执行），0 失败、0 错误、0 跳过。
- 本阶段新增/修改的关键用例均在全量中执行，包括统一搜索范围与关闭来源、统一播放队列、本地歌单重命名/排序/收藏、下载文件原子写、错误文案脱敏、性能实测。
- 首次全量因新增测试使用 JVM 专有 `initCause()` 导致 iOS 目标编译失败，已改为公共 `Throwable(message, cause)` 构造并重跑通过；失败与修复记录在 `docs/evidence/k6-15/defect-fixes.md`。

## 2. Android 单元测试

- `:androidApp:testDebugUnitTest`：`EXIT=0`。
- 10 个测试 XML，**41 个测试用例**，0 失败/错误/跳过。
- 包含：`DownloadFileSupportTest`（4）、`K615PerformanceEvidenceTest`（3）、`AndroidPlaybackResumePolicyTest`、`AndroidPlaybackRuntimeResumeTest` 等既有回归。

## 3. Android Debug 构建

- `:androidApp:assembleDebug`：`EXIT=0`。
- 产物：`androidApp/build/outputs/apk/debug/androidApp-debug.apk`，36 MB。
- 这不等于真机播放验收；没有安装到设备，也没有 adb/抓包证据。

## 4. iOS 共享代码编译

- `:shared:compileKotlinIosSimulatorArm64 :shared:compileTestKotlinIosSimulatorArm64`：`EXIT=0`。
- 仅编译 klib 与测试源码，未执行 iOS App link、未做 iOS 完整验收；符合 K6.15 的范围限定。

## 5. 关键链路集成测试

- 搜索→统一结果→真实来源曲目→播放队列：`UnifiedCatalogSearchAdapterTest`、`AppFeaturePortAdaptersTest`。
- 播放失败跨来源转移与候选上限：`CrossProviderPlaybackFailoverTest`。
- 本地歌单文件往返与本地 URI：`FileBackedLocalPlaylistRepositoryTest`、`LocalPlaylistFileCodecTest`。
- 下载索引损坏恢复与原子写：`DownloadFileSupportTest`。
- 异常脱敏：`UserFacingErrorMessagesTest`。
- 性能实测：`K615PerformanceEvidenceTest`。

## 6. 证据索引

- `docs/evidence/k6-15/all-tests.log`
- `docs/evidence/k6-15/android-unit-tests.log`
- `docs/evidence/k6-15/android-debug-build.log`
- `docs/evidence/k6-15/ios-shared-compile.log`
- `docs/evidence/k6-15/*.xml`（关键测试原始结果）
- `docs/evidence/k6-15/manifest.json`（SHA-256 清单）
