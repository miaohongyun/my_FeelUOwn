# K6.14 统一播放路由生产接入报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

`UnifiedPlaybackRouter` 已通过最小侵入式适配器进入生产播放链。它负责候选排序与排除决策，不替换现有 resolver、重定向安全、健康冷却、取消传播和平台播放器。

## 2. 接入点

- `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/UnifiedPlaybackRoutePlanner.kt`
- `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackSmartReplacementPolicy.kt`
- `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/CrossProviderPlaybackFailover.kt`
- `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackStartCoordinator.kt`
- `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/playback/PlaybackFeatureBinding.kt`

生产播放端口实现 `PlaybackUnifiedRouteDiagnosticPort`，`PlaybackStartCoordinator` 读取最近一次路由快照并输出诊断日志。

## 3. 最小侵入原则

`UnifiedPlaybackRoutePlanner.plan()` 只完成：

1. 把 `MusicTrack` 候选转换为 `CatalogTrackCandidate`；
2. 读取来源能力、启用集合与 Provider 顺序；
3. 标记本地、用户替换、普通在线来源的信任层级；
4. 调用 `UnifiedPlaybackRouter.plan()` 排序；
5. 返回排序后的 `MusicTrack` 与排除原因。

它不解析播放地址、不打开网络连接、不创建播放器实例。实际地址解析仍由原 Provider resolver 执行，因此 K6.9/K6.10 建立的受控重定向校验继续有效。

## 4. 过滤与排序

路由使用硬门禁过滤：不同录音、试听来源、用户关闭来源、重复来源、明显不可用候选。软策略（rights/capability/health/region）在适配器中保持关闭，避免改变既有播放链行为；来源能力声明仍用于完整曲目与试听判断。

排序考虑：用户本地选择 → 用户替换 → 已授权在线 → 官方合作 → 其他来源；同优先级按音质证据得分与 Provider 顺序。

## 5. 诊断快照

`PlaybackUnifiedRouteSnapshot` 记录目标曲目、计划 Provider 顺序、排除原因和最终选中 Provider。快照只记录决策，不伪造播放成功，不向 UI 暴露播放地址。

## 6. 验证

- `feature/playback/src/commonTest/kotlin/org/feeluown/mobile/UnifiedPlaybackRoutePlannerTest.kt`
- `feature/playback/src/commonTest/kotlin/org/feeluown/mobile/CrossProviderPlaybackFailoverTest.kt`
- `shared/src/commonTest/kotlin/org/feeluown/mobile/UnifiedCatalogSearchAdapterTest.kt`
- 全量测试通过，Android Debug APK 构建通过。

## 7. 边界

- 未做真机音频输出验收；
- 未新增官方 SDK Provider；
- 地址解析、HTTP/解码与持续播放状态仍由既有播放器链路负责；
- 没有把 HTTP 200 或路由计划成功写成播放成功。
