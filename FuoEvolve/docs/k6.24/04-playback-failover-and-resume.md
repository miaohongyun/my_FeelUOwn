# K6.24-04 Media3 播放与同曲线路级自动容错

## 一、线路标识传递链

1. `playback/api/.../PlaybackContracts.kt` 的 `PlaybackPayload` 新增 `backendId`、`upstreamKey`、`lineAttemptKey`、`startPositionMs`（均带默认值，向后兼容）。主中文聚合源 `StellarWaveProvider.resolveWithExcludedBackends` 填入真实命中 `audio.backendId`、`audio.upstreamKey` 与唯一 `lineAttemptKey`。
2. `PlaybackApplicationContracts.kt`：
   - `PlaybackState` 新增 `errorKind`、`errorBackendId`、`errorUpstreamKey`、`errorLineAttemptKey`、`activeLineAttemptKey`、`activeBackendId`；
   - `PlaybackRequest` 新增 `excludedBackendKeys`、`excludedCandidateTrackIds`、`startPositionMs`。
3. Android 链路 `FuoPlaybackService.kt`：`resolvePlaybackPayload` 调 `providerRepository.resolveExcluding(...)` 把排除集合与断点位置下发到 `KotlinProviderRepository.resolveTrackExcluding` → `StellarWaveProvider.resolveWithExcludedBackends` → `AggregateResolveRequest.disabledBackendIds`；`createMediaItem` 设置 `customCacheKey = url + "#line=" + lineAttemptKey`；`onPlayerError` 调 `classifyPlaybackException(error)` 并由 `publishPlaybackState()` 统一派生 `errorKind` 与失败线路三元组，避免后续状态发布覆盖。

## 二、错误分类映射（`PlaybackErrorClassification.kt` / `PlaybackMediaSourcePolicy.kt`）

| Media3 / 上游信号 | `PlaybackErrorKind` | 默认决策 |
|---|---|---|
| HTTP 401/403、地址过期/失效 | `ADDRESS_EXPIRED` | 同曲换线 |
| HTTP 404/410/5xx | `HTTP_ERROR` | 同曲换线 |
| `ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT` / `SocketTimeoutException` / 超时 | `TIMEOUT` | 同曲换线 |
| `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED` / `UnknownHostException` / IO | `NETWORK` | 同曲换线 |
| `ERROR_CODE_DECODER_*` / 解码失败 | `DECODE` | 同曲换线 |
| `ERROR_CODE_PARSING_*` / 解析不支持 | `PARSING` | 同曲换线 |
| 明确试听/会员/版权不可用 | `RIGHTS_OR_PREVIEW` | 停留错误态，不伪造替换 |
| 其余 | `UNKNOWN` | 同曲换线 |

## 三、同曲换线状态机（`PlaybackFeatureOwner.kt`）

```
引擎 Error → 校验 activeTrackId == failedTrack.id 且 errorLineAttemptKey 与活动线路一致
  → 记录失败线路 backendId/upstreamKey 到本次排除集合 + 后端级 60s 冷却（不拉黑整个聚合 Provider）
  → decideSameTrackSwitch(SmartReplace, errorKind, attemptCount, maxRetries=4)
       ├─ RETRY_SAME_TRACK → tryFailoverAfterEngineError：
       │    传 excludedBackendKeys / excludedCandidateTrackIds / startPositionMs 重新解析并起播
       └─ 预算耗尽 → ADVANCE_QUEUE（队列可播数 >1 且非单曲循环时切下一首并提示；否则停留 Error）
```

- 断点续播：仅当曲目已到达过 READY 且最后位置 >3_000ms 时取 `lastPositionByTrackId` 作为 `startPositionMs`；Android `FuoPlaybackService` 用 `setMediaSource(source, startPositionMs)` 起播即定位，非 Android 引擎由 payload 携带位置参数，不从 0 重播。
- 迟到旧回调：`onEngineState` 顶部比较 `errorLineAttemptKey` 与 `activeLineAttemptKey`，不一致直接忽略，不覆盖状态也不换线。
- 换线中暂停优先：`PlaybackStartCoordinator` 在真正调用 `playbackEngine.play` 前检查 `userPausedDuringRecovery` 或引擎当前 `Paused`，为真则只发布 Paused 状态、不自动出声；Android `FuoPlaybackService` 自有 `pauseRequestedDuringLoad` 门控。
- 用户手动切歌：`startPlayback`（非换线）递增 `playRequestSerial`、清零换线预算与排除集合并重置 `activeLineAttemptKey`，旧请求的迟到 resolve 因 serial 不匹配直接丢弃，绝不抢歌。

## 四、媒体源与安全

- `androidApp/build.gradle.kts` 新增 `androidx.media3:media3-exoplayer-hls:1.6.1`；`createMediaSource` 按 `isHlsPlaybackUrl(url)` 选择 `HlsMediaSource.Factory` 或 `ProgressiveMediaSource.Factory`。
- `sanitizeCdnHeadersForPlayer` 只保留 `Referer`/`User-Agent`，剔除 `Cookie`/`Authorization`；`DefaultHttpDataSource` 连接超时 8s、读取超时 10s、`setAllowCrossProtocolRedirects(false)`。
- `playbackCacheKeyForLine` 保证每个线路代次缓存槽独立，A 后端异常内容不污染 B 后端。
- `check` 测试：`feature/playback/src/commonTest/.../PlaybackErrorClassificationTest.kt`（`decideSameTrackSwitch` 预算/换线/推进纯函数）、`PlaybackStartCoordinatorTest.kt`、`CrossProviderPlaybackFailoverTest.kt`；`androidApp/src/test/.../PlaybackMediaSourcePolicyTest.kt`、`AndroidPlaybackPlanCodecTest.kt`。
