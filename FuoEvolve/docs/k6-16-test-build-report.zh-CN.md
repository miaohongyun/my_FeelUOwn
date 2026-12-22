# K6.16 自动化测试、构建与性能验证报告

## 1. 验证范围与边界

本报告只覆盖自动化验证、JVM 性能实测、Android 构建与现有静态检查，**不代表 Android 真机、模拟器、adb、设备抓包、设备网络切换或中国大陆网络验收**。按 K6.16 任务书，这些真机与网络专项统一留待 K6.18；本阶段也不要求 iOS 完整编译、链接或验收（仅共享代码编译检查）。

所有结论来自本机真实执行的日志与 JUnit XML，存放于 `docs/evidence/k6-16/`，SHA-256 清单见同目录 `manifest.json`。

## 2. 自动化验证结果

| 项目 | 命令 | 结果 | 证据 |
| --- | --- | --- | --- |
| 全量测试 | `allTests` | BUILD SUCCESSFUL（616 tasks，67 executed / 549 up-to-date） | `all-tests.log` |
| Android 单元测试 | `:androidApp:testDebugUnitTest` | BUILD SUCCESSFUL（13 套件，0 失败/错误/跳过） | `android-unit-tests.log` |
| Android Debug APK | `:androidApp:assembleDebug` | BUILD SUCCESSFUL，`androidApp-debug.apk` 35.8 MB | `android-debug-build.log` |
| 共享代码 iOS 编译 | `:shared:compileKotlinIosSimulatorArm64 :shared:compileTestKotlinIosSimulatorArm64` | BUILD SUCCESSFUL（编译通过，未 link） | `ios-shared-compile.log` |
| 静态检查与 Android 验证 | `ciArchitectureCheck ciAndroidTest` | BUILD SUCCESSFUL（301 tasks，含所有边界检查、`checkAppLoggerUsage`、Android host 测试） | `static-checks.log` |

全仓 JUnit XML 扫描汇总：**608 个测试套件、3,640 个 testcase、0 失败、0 错误、0 跳过**（含 desktopTest 与 testAndroidHostTest 双目标，故高于单一目标计数）。

### K6.16 新增/扩展测试

| 模块 | 测试类 | 用例数 | 覆盖 |
| --- | --- | --- | --- |
| androidApp | `DownloadFileSupportTest` | 19 | 损坏索引唯一备份、旧备份保留、ID3 头部严格校验、原子替换失败路径 |
| androidApp | `LocalMusicMigrationTest` | 14 | 真实 sqlite-jdbc 迁移：旧版本升级、旧行保留、幂等、部分失败回滚 |
| androidApp | `LocalMusicIndexSyncPolicyTest` | 10 | 权限拒绝/取消扫描保留索引、同标题不同文件保护 |
| androidApp | `OfflineAssetReconciliationTest` | 10 | 下载任务与离线资产双向对账、保留文件语义 |
| shared | `FavoriteCatalogTest` | 7 | 收藏类型契约、本地歌单收藏联动、跨类型隔离 |
| shared | `SearchHistoryPolicyTest` | 9 | 历史记录/去重/上限/删除/损坏 JSON |
| shared | `UnifiedCatalogSearchAdapterTest` | 新增 1 | 关闭搜索取消挂起请求、不显示旧结果 |
| feature:playback | `CrossProviderPlaybackFailoverTest` | 17（新增 4） | 本地/下载不切在线、文案脱敏、短试听拒绝 |
| core:model | `CatalogSearchMergerOptimizationTest` | 5 | 分桶合并正确性 + 1000 候选性能断言 |

关键测试 XML 已复制至证据目录：`download-file-safety.xml`、`database-migration.xml`、`mediastore-index-policy.xml`、`offline-asset-reconciliation.xml`、`favorites-catalog.xml`、`search-history-policy.xml`、`unified-catalog-search.xml`、`playback-failover.xml`、`merger-optimization.xml`。

## 3. 本机内存受限下的执行说明

本机物理内存 16 GB，验证期间可用内存约 2.7 GB。`allTests` 单次聚合 32 个模块、58 个测试任务，长时间单 daemon 生命周期反复触发 JVM native memory 崩溃（`G1 virtual space` / `Chunk::new` / `Error loading jvm.dll`），崩溃位置随机，与业务断言无关。

处理方式（不修改任何项目构建脚本、不降低断言、不删除测试）：

1. 通过 `-I scripts/k6-16-test-jvm.init.gradle.kts` 为所有测试 JVM 配置保守堆（384m）与 SerialGC；
2. daemon 采用 `-Xmx640m -XX:MaxMetaspaceSize=320m -XX:+UseSerialGC -XX:-UsePerfData`；
3. `scripts/k6-16-acceptance-grouped.sh` 逐模块独立 daemon 预热，使各模块测试真实跑通并进入 Gradle 缓存；
4. 最终单次 `allTests` 完整通过（BUILD SUCCESSFUL）。

该过程中发现并修复一处真实编译错误：K6.16-G 新增的 `CatalogSearchMergerOptimizationTest` 使用了已废弃的 `kotlin.system.measureTimeMillis`，在 iOS 测试目标（`compileTestKotlinIosSimulatorArm64`）下按错误处理；已改为项目既有 iOS 目标采用的 `kotlin.time.measureTime()`，最终 `allTests` 中该目标编译通过。

清理：所有 `hs_err_pid*.log` / `replay_pid*.log` 崩溃临时文件已删除，工作区无残留。

## 4. JVM 性能实测（非 Android 真机）

数据来源：`K615PerformanceEvidenceTest` 与 `CatalogSearchMergerOptimizationTest` 的真实执行输出，详见 `docs/evidence/k6-16/performance-measurements.md`。

| 项目 | 规模 | 优化前 | 优化后 | 判定 |
| --- | --- | --- | --- | --- |
| 统一曲库合并 | 600 候选 | 3095 ms | 495 ms | 低于 800 ms 目标 |
| 统一曲库合并 | 1000 候选 | 未测 | 262 ms | 无二次增长失控 |
| 卡片映射 | 600 张 | 77 ms | 94 ms | 百毫秒级，无退化 |
| ID3 前置写入 | 32 MB | 1612 ms | 362 ms | 流式复制，无整文件内存 |
| 录音身份比较 | 500 次 | 247 ms | 108 ms | 无退化 |
| 歌单编码 | 1000 首 | 38 ms | 27 ms | 无退化 |

所有数据为桌面 JVM 实测，不代表 Android 真机性能；身份识别门禁未降低，合并正确性由 `CatalogSearchMergerOptimizationTest` 与既有样本测试保证。

## 5. 未覆盖项

- Android 真机、模拟器、adb、设备抓包、设备 Wi-Fi/移动数据切换与 App 持续播放验收（留 K6.18）；
- 真实网络下载完整落盘与持续播放验收（留 K6.18）；
- iOS 完整编译、链接与验收（本阶段不要求）。
