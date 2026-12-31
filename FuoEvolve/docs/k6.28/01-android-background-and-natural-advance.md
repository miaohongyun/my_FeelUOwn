# K6.28 包 A：Android 后台播放、自然切歌间隙与预载正确性

## A1 控制通道迁移到 MediaController SessionCommand

- `FuoPlaybackService` 不再提供裸 `context.startService` 播放控制静态入口；`onStartCommand`（`FuoPlaybackService.kt:331`）只调用 `super.onStartCommand` 并返回 `START_STICKY`，仅用于系统/通知恢复。
- `MediaSession.Callback.onConnect`（`:279`）把 `CONTROL_SESSION_COMMANDS`（`:1263`）加入 `availableSessionCommands`，包含：
  `ACTION_PLAY`、`ACTION_PAUSE`、`ACTION_RESUME`、`ACTION_SET_STOP_AFTER_CURRENT`、`ACTION_SET_COLOROS_TRANSLATION_AVAILABLE`、`ACTION_STOP`、`ACTION_UPDATE_LOOKAHEAD`、`ACTION_SET_REPEAT_MODE`。
- `onCustomCommand`（`:294`）在 Service 主线程 `Handler(Looper.getMainLooper()).post` 分发到既有 `handleControlIntent`（`:337`），复用原 `playPlan`、generation 守卫与 repeat/lookahead 逻辑；立即返回 `SessionResult(RESULT_SUCCESS)`，不把长 resolve 挂进同步 future。
- `AndroidNativeAudioEngine.sendControlCommand`（`AndroidNativeAudioEngine.kt:473`）统一经已连接 `MediaController.sendCustomCommand` 发送；controller 未就绪时入队 `pendingControlCommands`，连接成功后 `flushPendingControlCommands` 顺序补发（`:497`）。发送/回调失败用 `AppLogger.w` 记录，不再静默吞错。
- 前台服务：依赖 Media3 `MediaSessionService` 对 controller 触发播放的原生前台管理与后台启动豁免，不手动调用 `startForeground`。
- **D2.1 仪器化息屏后台实测（AVD Medium_Phone / Android 17，`v4_backgroundAndScreenOff_naturalAdvanceAndRepeatSwitchSurvive`）**：HOME 切后台 + `KEYCODE_SLEEP` 息屏后保持息屏后台 11.883s，自然切歌 `晴天 -> 七里香`，检查点 position 由 5ms 推进到 606ms；仍处后台经 `setAppRepeatMode(SINGLE)` 与 `ACTION_UPDATE_LOOKAHEAD` 通道生效（`repeatModeAfter=1`）；logcat 中 `FATAL EXCEPTION` / `BackgroundServiceStartNotAllowedException` / `ForegroundServiceDidNotStartInTimeException` / 应用进程 `SecurityException` 均为 0（系统级 SELinux HAL 探测噪声 1 条单独记录）。**物理真机 ColorOS/MIUI 后台保活仍需用户实测（DEVICE_OUTPUT_VERIFIED = NOT_RUN）。**

## A2 预载失败分级

- `PlaybackPreloadRegistry.onPreloadFailed(token, activeGeneration, request, kind)`（`PlaybackPreloadRegistry.kt:59`）记录 `failedKindByKey`。
- `skippablePreloadFailedEntryIds()` 仅收录 `kind == PlaybackErrorKind.NO_SOURCE` 的 `queueEntryId`；`TIMEOUT` / `NETWORK` / `RIGHTS_OR_PREVIEW` 等均不进入预跳过集。
- `PlaybackState.preloadSkippableEntryIds`（`PlaybackApplicationContracts.kt:101`）由 Service 在 `publishPlaybackState` 等构造点统一填充（`FuoPlaybackService.kt:561/624/986/1040`）。
- `PlaybackFeatureOwner` 同步 `lastPreloadSkippableEntryIds`（`PlaybackFeatureOwner.kt:124/332`），`handleNaturalTrackEnded`（`:808`）传给 `queueOwner.nextSkipping`，`handleTrackExhausted`（`:853`）也只用该集合过滤，TIMEOUT 项仍获得试播机会。
- `clearFailedForRetry(request)` 在窗口重排重试时仅清失败标记，不动已就绪预载。

## A3 并发度 2、TTL 与 401/403 刷新

- `PreloadWindowController` 使用 `MAX_CONCURRENT_PRELOADS = 2` 个 worker 并发领取队首请求（`PreloadWindowController.kt:209/313`）；`takeInFlight` 只从登记表移除 Deferred，不取消 worker 的 await，被接管的键仍由同一次解析完成并写注册表。
- `PlaybackPreloadRegistry` 注入 `clock`，`readyAtMsByKey` 记录就绪时间；`PRELOAD_TTL_MS = 120_000L`（`:28`）。`consume`/`peekUsable`/`readyEntryIds` 对超时项视为未命中并清理。
- `isPreloadUrlExpired(url, nowMs)`（`PlaybackPreloadRegistry.kt:165` 起）检查 `expires/expire/deadline/timestamp/exp/ts` 秒级或毫秒级时间戳，小于 `now + 10_000ms` 判过期。
- `triggerExpiredUrlRefresh`（`FuoPlaybackService.kt:870`）在 HTTP 401/403 或 `ADDRESS_EXPIRED` 时，经 `ExpiredUrlRefreshGate`（`PlaybackPreloadRegistry.kt:218`，每首每 generation 最多 1 次）放行，排除刚失败的 `backendId` 重新解析并保留当前 position 续播；第二次失败才发布 Error 交 Owner。刷新失败只记 `AppLogger.w`。

## A4 自然切歌间隙与状态机收尾

- `DefaultLoadControl`（`FuoPlaybackService.kt:157`）：`minBufferMs=10_000`、`maxBufferMs=30_000`、`bufferForPlaybackMs=600`、`bufferForPlaybackAfterRebufferMs=1_000`。
- 字节预热：预载 `onReady` 前调用 `warmupPreloadBytes`（`:939`），对远程非 HLS 曲目用 `CacheDataSource` + `CacheWriter` 在 2s 超时内（`PRELOAD_WARMUP_TIMEOUT_MS=2_000`）拉取前 `1_048_576` 字节进与 `createMediaItem` 相同的 `mediaCacheKey`；只带 `sanitizeCdnHeadersForPlayer` 清洗后的头；失败只吞掉预热异常，不否定预载成功。
- 队列展示顺序：`PlaybackQueueCoordinator.nextSkipping` 与 `PlaybackFeatureOwner.handleTrackExhausted` 的绕回候选改为 `displayQueueEntries()`。
- `PlaybackLifecycleCoordinator.evaluateEnded` 增加 `currentQueueEntryId` 参数：`engineState.endedQueueEntryId != null && currentQueueEntryId != null && 两者不等` 时返回 `PlaybackEndAction.None`；`PlaybackFeatureOwner.startPlayback` 开头调用 `lifecycleOwner.clearAutoAdvanceEligibility()`。
- **D2.1 仪器化自然切歌间隙实测**（`v3a_naturalEndAdvance_advancesExactlyOnceWithMeasuredGap`，3 次真实自然过渡 `晴天→七里香→夜曲→晴天`）：原始 `gapMs = [201, 441, 245]`，中位数 245ms（≤1500ms），最大 441ms（≤2500ms），单 MediaItem 时间线项数 1；`v2` 单曲循环真实回绕 `298860ms → 96ms` 且标题未变；`v3b` 无源预跳过 403ms 到达曲 3、连续 8 首无源推进 0 次且未绕回首曲。

## A5 测试

- `feature/playback/src/commonTest/.../K628NaturalAdvanceIntegrationTest.kt`：真实 `PlaybackFeatureOwner` + 队列/生命周期协调器，覆盖 TIMEOUT 先试播曲 2、NO_SOURCE 直接跳过曲 2、迟到 `endedQueueEntryId` 不重复推进。
- `androidApp/src/test/.../K628PreloadRegistryAndWindowTest.kt`：并发峰值 2 且第 2 项 1s 就绪、`takeInFlight` 单次解析、失败分级、TTL 119s/121s、URL 过期、401/403 刷新闸门。
- `K627OwnerPreloadIntegrationTest` 旧用例更新：这些用例模拟的是“确认无源”跳过，补充 `preloadSkippableEntryIds` 显式标注 NO_SOURCE；行为断言未放宽。

> D2.1 仪器化测试（v1~v4）已在 AVD `Medium_Phone`（Android 17）真实通过，5 项 XML tests=5 / failures=0 / errors=0 / skipped=0；v5 零配置首屏冒烟与 Release APK 验签由 `scripts/k6-28-emulator-verify.py` 汇总到 `docs/evidence/k6-28/emulator-instrumented-results.json`。物理真机与听音仍为 NOT_RUN。
