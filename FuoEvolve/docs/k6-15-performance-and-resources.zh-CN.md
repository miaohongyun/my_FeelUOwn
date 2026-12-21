# K6.15 性能与资源检查（实测）

## 1. 方法与边界

- 测试：`androidApp/src/test/kotlin/org/feeluown/mobile/K615PerformanceEvidenceTest.kt`。
- 环境：本机 JVM 单元测试（JDK 17），`measureTimeMillis` 直接计时；XML 中 `K615_PERF` 行是真实输出，不是估算。
- 原始证据：`docs/evidence/k6-15/android-unit-tests.log` 与 `androidApp/build/test-results/testDebugUnitTest/TEST-org.feeluown.mobile.K615PerformanceEvidenceTest.xml`（见 manifest）。
- 边界：这不是 Android 真机性能数据；没有网络请求、没有主线程埋点、没有内存采样，不能外推为设备帧率或流量结论。

## 2. 实测结果

| 场景 | 数据规模 | 实测耗时 |
| --- | --- | --- |
| 统一搜索候选合并 `CatalogSearchMerger.merge` | 600 个候选 | 2329 ms |
| 卡片展示映射 `CatalogPresentationMapper.toCards` | 600 张卡片 | 77 ms |
| 录音身份比较 `RecordingIdentityMatcher.compare` | 500 对 | 64 ms（匹配 3 对） |
| 歌单 `.fuo` 编码 | 1000 首、43805 字节 | 23 ms |
| ID3 标签前置写入 `DownloadFileSupport.prependId3Tag` | 32 MiB 音频文件 | 353 ms |

## 3. 结论

- 展示映射、身份比较、歌单编码与 32MB 文件流式 ID3 写入在本机 JVM 上均为毫秒到百毫秒级；没有把整首歌读入内存。
- 600 候选合并耗时 2.3 秒，主要来自录音身份两两比较。实际搜索结果通常远小于该规模，但这是已知的性能上界风险；本阶段没有为追求速度放松身份匹配或版权门禁。
- K6.15 已把版本选项从“每张卡片扫描全部结果”改为按规范化标题预分组，把播放卡片查找从线性扫描改为 `canonicalTrackId` 索引；上述 600 卡片映射实测约 77ms。
- 本地搜索在 `withTimeout` 的协程中执行，下载与文件哈希使用 IO 调度与流式缓冲；本阶段没有在主线程增加全文件读取、完整哈希或阻塞网络调用。

## 4. 未做

- 真机冷启动、搜索首屏、快速切歌、大队列、后台服务存活与内存峰值未测。
- 图片/歌词缓存命中率、重复请求合并、设备网络切换未测。
- 不得用以上 JVM 数据替代 K6.18 的设备专项验收。
