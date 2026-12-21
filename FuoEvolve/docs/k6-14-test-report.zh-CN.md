# K6.14 测试与构建报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 总览

| 项目 | 结果 |
|---|---|
| 全量测试 | 3,491 次执行，0 失败、0 错误、0 跳过 |
| Android Debug APK | BUILD SUCCESSFUL，36M |
| iOS arm64 + Simulator Kotlin 编译 | BUILD SUCCESSFUL |
| iOS 测试源编译 | BUILD SUCCESSFUL |
| Desktop 编译 | BUILD SUCCESSFUL |
| 工作分支 | `work/android-community-discovery` |
| master | 未修改 |

## 2. 测试范围

- 稳定身份与迁移：`CatalogIdentityHardeningTest`
- 授权导入：`AuthorizedCatalogImporterTest`
- 性能与平台状态：`K614ProductionIntegrationTest`
- 本地音质与 SHA：`LocalAudioInspectionHardeningTest`
- 统一搜索：`UnifiedCatalogSearchAdapterTest`
- 播放路由：`UnifiedPlaybackRoutePlannerTest`
- 跨 Provider 回退：`CrossProviderPlaybackFailoverTest`
- 既有播放回归：`ProviderPlaylistFeatureTest`
- Desktop 本地扫描持久化：`DesktopLocalMusicRepositoryTest`

## 3. 验证期间修复的问题

1. **iOS 测试源编译失败**：`K614ProductionIntegrationTest` 使用废弃的 `measureNanoTime`，iOS 目标将告警视为错误。改为 `kotlin.time.measureTime()` 并使用 `inWholeMilliseconds`。
2. **全量测试智能替换回归**：`PlaybackSmartReplacementPolicy` 在 `preRankedCandidates` 非空时把 `allowProviderSearch` 设为 false，导致候选阶段被关闭。改为 `allowProviderSearch = allowSearch`，保留“预排序不重复搜索但仍尝试候选”的语义。
3. **Desktop 只读 Map 写入**：K6.14 早期 `DesktopLocalMusicRepository` 扫描回填时 `overrides` 为只读 Map，改为 `readMetadataOverrides().toMutableMap()`。
4. **iOS 平台源码适配**：`Dispatchers.IO` 改为 `Dispatchers.Default`；`memcpy` 显式导入；`ExperimentalForeignApi` 显式 opt-in；可选专辑字段使用 `contentOrNull.orEmpty()`。

## 4. 构建命令要点

- Gradle 启动 JVM：JDK 17.0.5；
- Android SDK：`D:/Android/SDK`；
- Desktop toolchain：本机 JDK 25.0.5.1+2，不进仓库；
- 内存受限环境：`--no-daemon --max-workers=1`，`GRADLE_OPTS` 设置堆与 Metaspace；
- Kotlin 编译器：`-Dkotlin.compiler.execution.strategy=in-process`；
- `TMP/TEMP/TMPDIR` 显式设置，避免 Kotlin compiler alive 文件落到系统目录。

## 5. 兼容性保护

以下既有能力未被改写语义：

- `TrackLicense` 与 `evaluateDownloadPermission`；
- `CrossProviderPlaybackFailover`；
- 现有播放器与 resolver；
- `LocalMusicRepository`；
- Provider 启用与排序；
- 设置迁移与分享配置；
- 全部音源关闭语义；
- 用户音质偏好；
- 本地重复文件不自动删除。

## 6. 未验证

- 真机、模拟器运行、ADB、设备抓包；
- 设备 Wi-Fi/移动数据切换与中国大陆网络；
- iOS Swift 原生层在 macOS 上编译与 App 链接；
- 真实中文授权歌曲的完整播放闭环。

## 7. 证据

- `docs/evidence/k6-14/all-tests.log`
- `docs/evidence/k6-14/android-debug-build.log`
- `docs/evidence/k6-14/ios-compile.log`
- `docs/evidence/k6-14/ios-test-compile.log`
- `docs/evidence/k6-14/desktop-compile.log`
- `docs/evidence/k6-14/test-summary.json`
- `docs/evidence/k6-14/build-status.json`
