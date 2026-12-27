# K6.25 包 C：播放闭环、换线责任归属与队列恢复

> 基线 `452dc0244afe099c069399dda32aba28e80b2484`，分支 `work/android-community-discovery`。
> 目标：区分「解析无源」与「流播放失败」，预加载失败与当前首彻底隔离，用户暂停恢复不自动响，缓存键稳定复用，Provider 健康按内容属性豁免冷却。

## 1. 解析无源 vs 流播放失败

文件：`feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackErrorClassification.kt`

- 新增 `PlaybackErrorKind.NO_SOURCE`，其 `prefersSameTrackSwitch() == false`。
- `PlaybackFeatureOwner` 用结构化错误分类（`PlaybackErrorClassification` / `NextTrackRecoveryPolicy.classifyResolveFailure`）替代硬编码 `HTTP_ERROR` 与只匹配英文 `media not found` 的旧文案判定。`NO_SOURCE` 允许按队列推进一次，但不进入同曲换线循环（`PlaybackFeatureOwner.kt:776`）。
- 流播放失败（如 `ADDRESS_EXPIRED` / `NETWORK` / `TIMEOUT`）才走断点换线：保留 `startPositionMs`，换线后端从断点恢复，`Loading` 不闪回 0。

## 2. 换线责任归属（最终选择与原因）

**最终选择**：Android 内部播放引擎（Media3 / `FuoPlaybackService`）的队列状态机负责推进换线与跳过；`PlaybackFeatureOwner` / `PlaybackStartCoordinator` 负责下发 `startPositionMs`、`excludedBackendKeys` 并响应状态与错误分类。

**原因**：
- 真实 Media3 播放器实例在 Android Service 内，只有它能拿到 `PlaybackException` 的 HTTP 状态码与播放位置；把换线决策与队列推进放在 Service 状态机，可避免在 commonMain 里伪造播放器状态。
- `PlaybackFeatureOwner` 作为跨平台状态机，接收结构化失败分类后决定「同曲换线 / 跳过 / 保持暂停」，并通过 `PlaybackStartCoordinator` 下发带断点与排除集的重新开始请求；跨源智能替换由 `CrossProviderPlaybackFailover` 在候选门禁内完成。
- JVM 故障注入测试（`K625PlaybackStateMachineFaultInjectionTest`）以 fake `PlaybackEngine` + fake `PlaybackProviderPort` 直接驱动生产 `PlaybackFeatureOwner` + `PlaybackStartCoordinator`，验证责任边界上的状态迁移，但明确标注为 `SIMULATED_STATE_MACHINE_ONLY`，不冒充真实 Media3 渲染。

## 3. 预加载失败隔离与有限连跳

文件：`androidApp/src/main/kotlin/org/feeluown/mobile/NextTrackRecoveryPolicy.kt`

- 从 `FuoPlaybackService` 剥离为纯状态机，便于确定性 JVM 单测：
  - `preloadFailureOutcome(throwable)` 返回 `shouldPublishCurrentTrackError = false` —— 预加载下一首失败绝不写 `pendingPreloadError`，当前首保持 `Playing`。
  - `decideAtEndOfTrack(isRepeatSingle, hasMoreTracks, failureKind)`：
    - 单曲循环（`isRepeatSingle`）→ `HoldNoSource` 不连跳；
    - 非可恢复错误 → `StopWithError`；
    - 队列耗尽或 `consecutiveSkips >= maxConsecutiveSkips`（默认 5）→ `StopWithError("这首歌暂时没有可播放的来源")`；
    - 否则 `SkipToNext` 并累加连跳计数，用户手动点播 `resetOnManualPlay()` 清零。
- 失败分类全部基于结构化类型（`NO_SOURCE` / `TIMEOUT` / `PARSING`），用户可见文案不暴露域名、API、Provider 名或后端 ID。

## 4. 用户暂停恢复不自动响

文件：`feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackFeatureOwner.kt`

- `userPausedDuringRecovery: Boolean`（`:103`）在换线待决期间用户主动暂停时真实置位（`:318`、`:782`），恢复条件满足时读取该标志（`:192`、`:662`、`:693`），不自动 `play`，状态保持 `Paused`；新一轮用户主动播放或恢复时清零（`:322`、`:401`、`:786`）。
- 故障注入 `fault5_pause_during_recovery` 验证：`Playing@12000 → Loading(ADDRESS_EXPIRED)@12000 → Paused@12000`，不再自动出声。

## 5. 稳定缓存键

文件：`androidApp/src/main/kotlin/org/feeluown/mobile/PlaybackMediaSourcePolicy.kt:31`

```kotlin
internal fun mediaCacheKey(trackId: String, backendId: String?, url: String): String {
    val normalizedPath = url.substringBefore('?').substringBefore('#')
    return "media|$trackId|backend=${backendId.orEmpty()}|path=$normalizedPath"
}
```

- 去掉每次换线自增的 `lineAttemptKey` 与过期签名 query，同一首歌换签名 URL 后仍命中本地已缓存分片；不同曲目/不同后端严格隔离。
- `lineAttemptKey` 只用于回调身份归属（`FuoPlaybackService.kt:778` 用 `mediaCacheKey(track.id, payload.backendId, url)` 设 `setCustomCacheKey`），绝不混入缓存 key。
- 单测：`PlaybackMediaSourcePolicyTest.mediaCacheKeyIsStableAcrossSignaturesAndLineAttempts`。

## 6. Provider 健康粒度（内容属性豁免冷却）

文件：`feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackProviderHealth.kt:95`

- 仅显式传入 `ContentUnavailable` / `CopyrightUnavailable` 时按内容属性豁免冷却：只累加 `failedResolves`，不进入冷却、不触发 15s / 长冷却；
- 未显式传 `kind`（null）按 `Network` 源故障处理，维持冷却保护；
- `CrossProviderPlaybackFailover.kt:175` 在解析无候选/版权不可用时显式传 `ContentUnavailable`。
- 单测：`K625ProviderHealthTest` 与 `CrossProviderPlaybackFailoverTest.healthMovesThroughCooldownDegradedAndUnavailable`。

## 7. 生产状态机故障注入证据

`docs/evidence/k6-25/fault-injection-jvm.json` + `feature/playback/build/test-results/desktopTest/TEST-org.feeluown.mobile.K625PlaybackStateMachineFaultInjectionTest.xml`：7 场景全绿（`runTest` 虚拟时间，无 `Thread.sleep`）：

| 场景 | 关键状态迁移摘要 |
|---|---|
| fault1 首线路 403 换线 | `Loading → Loading(b1) → Playing(b1) → Loading(ADDRESS_EXPIRED,b1) → Loading(b2)` |
| fault2 30s 断流断点恢复 | `Playing@30000 → Loading(NETWORK,b1)@30000 → Loading(b2)@30000` |
| fault3 下一首全源无源跳过 | 当前首播完不报错，自动跳到再下一首 |
| fault4 无源点击有限解析 | 解析次数 ≤ 2 轮即跳过，不循环 4 轮 |
| fault4b 单曲循环保护 | 单曲循环下无源不连跳 |
| fault5 换线中用户暂停 | `Playing@12000 → Loading(ADDRESS_EXPIRED) → Paused@12000` 不自动响 |
| fault6 连续切歌 A→B→C 迟到错误 | 旧线路迟到错误被丢弃，最终 `Playing(backend-C)` |

调度器侧「首后端 403/超时 → 竞速自动切到另一后端」由 `AggregateSchedulerTest` 覆盖（`K6_25 首后端403经真实预检拒绝后竞速切换且耗时符合预算`：生产 `AggregateBackendScheduler` + 真实 `KtorStreamPreflightProbe` + MockEngine 403，胜出后端非 403/挂起后端且耗时 <2s；以及 `单后端超时拖不垮整体并回退到下一后端`、`K6_25 首批全挂起时按 staggerDelay 启动第二批并在预算内胜出`、`K6_25 in-flight follower 不被竞速胜者的取消波及`）。

> 证据边界：以上均为 JVM 生产状态机层验证（`SIMULATED_STATE_MACHINE_ONLY`）。真实 Android Media3 渲染与物理扬声器出声见 `docs/evidence/k6-25/device-check.log`：本机无实体 Android 设备，AVD `Medium_Phone` 尝试启动（PS16K 镜像强制 4096MB guest RAM，宿主可用内存降至 ~1.11GB，`emulator-5554` 持续 `offline` 未达 `boot_completed`）后终止，故 `PLAYER_PLAYBACK_VERIFIED` 模拟器实测项为 `NOT_RUN`（生产状态机层 `SIMULATED_STATE_MACHINE_ONLY`），`DEVICE_OUTPUT_VERIFIED` 为 `NOT_RUN`。
