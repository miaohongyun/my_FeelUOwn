# K6.14 性能报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

K6.14 的关键性能数据来自最终全量测试生成的 JUnit XML，不使用文件写入时间代替计算耗时。500 候选 × 3 轮合并耗时 3322ms，8MB 分块 SHA-256 耗时 162ms，均低于测试阈值。构建与自动化测试全部完成。

## 2. 搜索合并性能

| 指标 | 数值 | 上限 | 结果 |
|---|---:|---:|---|
| 候选数 | 500 | — | — |
| 合并轮数 | 3 | — | — |
| 总耗时 | 3322ms | 20000ms | 通过 |

优化点：

- `CatalogSearchMerger` 增加保守预筛；
- 缓存归一化标题、时长、ISRC、音频指纹；
- 时长差超过 20 秒或标题不一致时跳过昂贵比较；
- ISRC/指纹一致时直接进入身份比较。

## 3. 本地文件检查性能

| 指标 | 数值 | 上限 | 结果 |
|---|---:|---:|---|
| 数据大小 | 8,388,608 字节 | — | — |
| 分块大小 | 65,536 字节 | — | — |
| SHA-256 总耗时 | 162ms | 10000ms | 通过 |

实现使用 `StreamingSha256.update(input, offset, length)`，避免将整首歌一次性读入内存。Android 通过 `ContentResolver` 流式读取，Desktop 使用 64KB buffer，iOS 依赖原生侧提供可读文件证据。

## 4. 构建耗时

| 任务 | 结果 | 耗时 |
|---|---|---:|
| `allTests` | BUILD SUCCESSFUL | 7m54s |
| `:androidApp:assembleDebug` | BUILD SUCCESSFUL | 2m11s |
| iOS arm64/模拟器 Kotlin 编译 | BUILD SUCCESSFUL | 1m56s |
| `:desktopRuntime:compileKotlin :desktopApp:compileKotlin` | BUILD SUCCESSFUL | 40s |

## 5. Desktop 工具链

K6.13 中 Desktop 因缺少 JDK 25 toolchain 未编译。K6.14 在本机下载并解压 Temurin JDK 25.0.5.1+2 到 `~/.gradle/jdks/jdk-25.0.5.1+2`，构建时通过 `-Dorg.gradle.java.installations.paths=...` 显式指定。该 JDK 不进入仓库，不改变项目 toolchain 配置。

## 6. 未测项目

- 真实网络搜索响应时间；
- 来源超时比例与取消费时；
- 播放地址解析耗时与失败回退耗时；
- 真机本地扫描耗时；
- 设备 Wi-Fi/移动数据切换。

这些项目必须在最终设备验收阶段用真实环境测量，不能用本地样例数据冒充。

## 7. 证据

- `docs/evidence/k6-14/performance.json`
- `docs/evidence/k6-14/build-status.json`
- `docs/evidence/k6-14/all-tests.log`
- `docs/evidence/k6-14/android-debug-build.log`
- `docs/evidence/k6-14/ios-compile.log`
- `docs/evidence/k6-14/desktop-compile.log`
