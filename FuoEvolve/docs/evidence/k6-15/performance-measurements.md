# K6.15 性能实测原始记录

来源：`androidApp/src/test/kotlin/org/feeluown/mobile/K615PerformanceEvidenceTest.kt`
环境：本机 JVM 单元测试（JDK 17），`measureTimeMillis`。以下为测试 XML 中 `K615_PERF` 行的原文摘录，不是估算。

```
K615_PERF merge_candidates=600 elapsed_ms=2329
K615_PERF presentation_cards=600 elapsed_ms=77
K615_PERF id3_prepend_bytes=33554432 elapsed_ms=353
K615_PERF recording_identity_comparisons=500 elapsed_ms=64 matched=3
K615_PERF playlist_encode_tracks=1000 elapsed_ms=23 bytes=43805
```

说明：
- 原始 XML 见 `performance-measurements.xml`（由 `K615PerformanceEvidenceTest` 的 testcase system-out 复制）。
- 这不是 Android 真机数据，也不是网络性能数据；不得用于替代 K6.18 设备专项验收。
