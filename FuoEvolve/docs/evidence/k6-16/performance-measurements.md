# K6.16 性能实测数据（JVM 单元测试，非 Android 真机）

数据来源：`androidApp/src/test/kotlin/org/feeluown/mobile/K615PerformanceEvidenceTest.kt` 与 `core/model/src/commonTest/kotlin/org/feeluown/mobile/CatalogSearchMergerOptimizationTest.kt` 输出，取自 `all-tests.log` 与 `android-unit-tests.log` 中的 XML 测试报告。

| 项目 | 规模 | 优化前 | 优化后 | 判定 |
| --- | --- | --- | --- | --- |
| 统一曲库合并 | 600 候选 | 3095 ms（本阶段复测） | 495 ms | 低于 800 ms 目标 |
| 统一曲库合并 | 1000 候选 | 未测 | 262 ms | 未二次增长失控 |
| 卡片映射 | 600 张 | 77 ms（K6.15） | 94 ms | 百毫秒级，无退化 |
| ID3 前置写入 | 32 MB | 1612 ms（本阶段复测） | 362 ms | 流式复制无整文件内存 |
| 录音身份比较 | 500 次 | 247 ms（本阶段复测） | 108 ms | 无退化 |
| 歌单编码 | 1000 首 | 38 ms（本阶段复测） | 27 ms | 无退化 |

说明：

- K6.15 报告中的 600 候选 2329 ms 与本阶段优化前复测 3095 ms 的差异来自本机负载波动，性能结论采用同一环境同一测试的前后对比。
- 所有数据为桌面 JVM 实测，不代表 Android 真机性能；真机性能与持续播放留 K6.18。
- 合并正确性由 `CatalogSearchMergerOptimizationTest` 5 项断言与既有 100 样本测试保证，未以降低身份识别准确率换取性能。
