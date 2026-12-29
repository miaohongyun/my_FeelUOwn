# K6.27 文档 03：单 MediaItem 时间线收口、预检窗口修正与跨源全后端补全（包 C）

## 1. 单 MediaItem 时间线语义（C1，修 G05）

### 1.1 时间线只保留当前 1 项
- `FuoPlaybackService` 的 `PreloadWindowController.onReady` 不再调用 `player?.addMediaSource(...)`；预载成果只写入纯 Kotlin `PlaybackPreloadRegistry<PreparedPlayback>`（`androidApp/src/main/kotlin/org/feeluown/mobile/PlaybackPreloadRegistry.kt`）。
- ExoPlayer 时间线始终只有当前正在播的 1 个 `MediaItem`：`playPlan` 仅在解析完成后 `setMediaSource(prepared.mediaSource, startPosition)`，不再追加任何后续整曲或分段；`applyRepeatModeChange` 的 `removeMediaItems` 仅保留为防御性清理。
- 预载键 `preloadKeyOf(request) = "${queueEntryId ?: track.id}:${requestedPartIndex ?: 0}"`，同曲多分段互不覆盖；`PlaybackPreloadRegistry` 维护键 → 队列项 ID / generation 映射、ready/failed 键集合，旧 generation 迟到回调一律拒绝。

### 1.2 预载消费与在途共享
- `playPlan(plan)`：先 `preloadController.takeInFlight(firstKey)` 接管同一项正在进行的预载 `Deferred`，再停旧窗口；随后按新窗口 `retainWindow(plan)` 清理窗口外旧预载，`consume(first)` 命中就绪预载时直接 `setMediaSource(prepared.mediaSource)` 起播，不重新调用 `resolvePlayback`。仅当起播位置、手动替换选择、排除后端/上游/线路与排除候选全部匹配（`isPreloadReusableForRequest`）才复用，否则丢弃重解析。
- `PreloadWindowController` 每次在途解析登记为 `CompletableDeferred` + 独立 lazy Job：起播接管后共享同一次上游解析；解析异常封进 `Deferred`，不向父作用域传播。
- 等待在途预载受 `resolveBudgetMs` 约束；自然播完推进到非预载命中曲目时由 Owner 下发 `NATURAL_ADVANCE_RESOLVE_TIMEOUT_MS = 5_000L` 预算（Service `resolvePlayback` 仍按 1s..8s 夹取）。

### 1.3 预载结果对 Owner 可见
- `PlaybackState` 新增 `preloadReadyEntryIds: Set<Long>`、`preloadFailedEntryIds: Set<Long>`（默认空集，兼容全部旧构造点与 fake engine）；Service 在 `publishPlaybackState`、Loading 初始态、解析失败态与 `prepared == null` 分支均发布注册表集合。
- 无 `queueEntryId` 的兜底键不发布为队列项 ID。

### 1.4 统一推进出口与循环模式切换
- `PlaybackFeatureOwner` 的 `autoAdvance` 改为 `handleNaturalTrackEnded()`：自然播完视为成功并 `advanceGuard.onTrackPlaying()` 清零连跳守卫；由 `PlaybackQueueCoordinator.nextSkipping(preloadFailedEntryIds)` 按展示顺序跳过预载失败项，SINGLE 重播与多分段 parts 推进保持原路径；后续候选全部失败时仅在同轮绕回未失败项（有失败项时不再重播当前曲），全部失败则停止并发 `PLAYBACK_UNAVAILABLE_STOP_MESSAGE`，不 `playMainIndex(0)` 无限循环。
- `handleTrackExhausted` 候选同时排除 `preloadFailedEntryIds`；新增 `fallbackKeyFor(entryId, trackId)` 统一记录与查询的兜底去重键（按 mainQueue 实际 occurrence 下标，修复原记录用 occurrence、查询用 0 的错位）。
- `PreloadWindowController.updateWindowPreservingStats(token, requests)` 只替换待预载队列，保留 `attemptCounts`/`failedPreloadsById`/`readyIds` 并取消窗口外 stale 在途预载；`applyRepeatModeChange` 与 `ACTION_UPDATE_LOOKAHEAD` 改走该方法，不再整表 `reset` 清零重试计数。
- 多分段：`enqueueRemainingParts` 仍把后续 part 放入预载队首（按 `entry:partIndex` 登记 generation），但绝不进时间线；当前 part 播完由 Owner 既有 `playPlaybackPartOffset(1)` 发起下一 part `playPlan`，Service 消费对应 part 预载键。该衔接已由注册表键规则与 Owner 集成测试覆盖；真实 ExoPlayer 多段渲染留待包 D 模拟器验证。

## 2. 预检窗口修正（C2，修 G06）

`AggregateScheduler`：
- `InFlightEntry.deadlineMs` 改为 `preflightDeadlineMs`，存「预检允许完成的最晚 deadline」= `minOf(lineDeadlineMs + PREFLIGHT_OVERTIME_MAX_MS, requestDeadlineMs)`；follower 等待对齐该值。
- `MIN_PREFLIGHT_WINDOW_MS = 300L`（硬门槛）、`MIN_PREFLIGHT_RESERVE_MS = 600L`（executor 预算预留）、`PREFLIGHT_OVERTIME_MAX_MS = 1_500L`（预检可借用单线 deadline 之外至多 1.5s，且绝不超请求总 deadline）。
- executor 预算 `remainingForLine - 600ms`，预检预算 `minOf(config.preflightTimeoutMs, preflightDeadlineMs - now)`，解决旧 400ms 窗口误杀 4.4s executor + 1.2s 预检的场景。
- 测试：`AggregateSchedulerTest` 将旧「4.4s+1.2s 超时」用例更新为 C2 新语义（断言成功、总耗时 5.6s、预检实际拿到 ≥1000ms 预算），并新增「预检 overtime 绝不超过请求总预算」用例（4.4s+1.8s 在 6s 总预算下必须 Timeout 且 ≤6.3s）。

## 3. 跨源兜底全后端补全（C3，修 G07）

`StellarWaveProvider.resolveUsingAggregatePool`：
- 只要 `platformIds` 未覆盖全部 `BACKEND_SUPPORTED_PLATFORMS`，先做一次「快速部分收获」渐进补全：`enrichBudgetMs = minOf(1_000L, budget * 15 / 100).coerceAtLeast(400L)`；`enrichPlatformIds` 支持 `earlyReturn`，收到 ≥2 个后端支持平台（或 QQ+Kugou 齐备）即通过 `transformWhile` 提前结束，不傻等满 1s。
- 补全走包 B 收紧后的 `TrackIdentityAnchor.isBindable`，翻唱/合辑 ID 不混入 `platformIds`；补全耗时从外层 `totalBudgetMs` 扣减（`remainingBudget = totalBudgetMs - elapsed`），不出现 1s + 8s 变 9s。
- 测试：新增 `K627CrossSourceEnrichmentTest`（3 项：原生 QQ 曲目补全酷狗/QQ 后 `xinghai-kg` 兜底胜出、补全 hang 住 ≤ 预算回退且总预算已扣减、翻唱条目不混入 platformIds）；更新 `K625StellarWaveIdentityAndFallbackTest` 中「已知平台 ID 不得触发关键词搜索」旧断言为 C3 新语义。

## 4. 包 C 测试与门禁证据

- 新增 `androidApp/src/test/.../K627PlaybackTimelineStrategyTest`（6 项）：预载第 2、3 首失败第 4 首就绪发布 `failed={2,3}`/`ready={4}`；首项命中就绪预载直接消费且 resolve 调用次数不增；在途预载被 `takeInFlight` 接管后共享同一 Deferred（解析次数 1）；旧 generation 回调被拒绝；`isPreloadReusableForRequest` 拒绝排除后端/线路/续播位置/手动替换/排除候选；真实 `PreloadWindowController` 下 SINGLE↔QUEUE 切换 10 次同一无源项总尝试次数 ≤2。
- 新增 `feature/playback/src/commonTest/.../K627OwnerPreloadIntegrationTest`（4 项，真实 `PlaybackFeatureOwner` + fake engine）：预载 2、3 失败 4 就绪时 Ended 直接播第 4 首且队列下标同步到 3；第 2 首失败第 3 首就绪时 Ended 直接播第 3 首；后续全部失败且 RepeatMode.QUEUE 时停止并给出 `PLAYBACK_UNAVAILABLE_STOP_MESSAGE`、不绕回；Error NO_SOURCE 跳过同时排除预载失败项。
- 门禁（`build/k6-27-logs/pkgC-gate-1.log`，BUILD SUCCESSFUL）：
  - `:provider:runtime:desktopTest`：14 套件 / 94 用例，0 失败 / 0 错误 / 0 跳过；
  - `:provider:stellarwave:desktopTest`：7 套件 / 29 用例，0 失败 / 0 错误 / 0 跳过；
  - `:feature:playback:desktopTest`：50 套件 / 207 用例，0 失败 / 0 错误 / 0 跳过；
  - `:androidApp:testDebugUnitTest`：29 套件 / 182 用例，0 失败 / 0 错误 / 0 跳过；
  - 合计 512 用例 0 失败/错误/跳过；`ciArchitectureCheck` PASS。
- 边界说明：`FuoPlaybackService` 的 ExoPlayer 接线本身无法在无 Robolectric 的 JVM 单测中实例化，已由纯 Kotlin 注册表/控制器测试覆盖策略层；真实 APK 时间线只有 1 个 MediaItem 与连续播放行为留待包 D 模拟器实测验证。
- 历史证据保护：运行 `:feature:playback:desktopTest` 会因既有测试副作用重写 `docs/evidence/k6-25/fault-injection-jvm.json`，本次已 `git checkout` 还原，不纳入包 C 改动。

## 5. 架构决策索引（与包 C 提交 `faa1a26` 对齐）

本文件是按计划书 D4 命名规范保留的 `03` 主文档，与 `03-single-timeline-preflight-and-cross-source.md` 内容一致，并补充以下架构决策要点，便于第 9 节 C1/C2/C3 逐项核对：

- **单 MediaItem 决策**：ExoPlayer 时间线只保留当前 1 项，杜绝「Service 往时间线塞后续曲」与「Owner 唯一推进」双写；预载只缓存 `PreparedPlayback` 结果，切歌统一走 `PlaybackFeatureOwner` → 新 `playPlan` → `PlaybackPreloadRegistry.consume`。
- **readyPreloads / in-flight 复用**：`PlaybackPreloadRegistry<T>` 记录 ready/failed/generation/entryId 四张映射，`PreloadWindowController.takeInFlight` 让起播接管同一 `Deferred`，`updateWindowPreservingStats` 跨 generation 保留 `attemptCounts`/`failedPreloadsById`，`applyRepeatModeChange` 切 10 次循环模式不重复触发上游解析。
- **PlaybackState 新增字段**：`preloadReadyEntryIds: Set<Long>`、`preloadFailedEntryIds: Set<Long>`。
- **Ended 与 Error 统一推进**：`autoAdvance` 调 `handleNaturalTrackEnded()`，`queueOwner.nextSkipping(failedIds)` 跳过已知预载失败项；`handleTrackExhausted` 同样过滤失败集。
- **parts 处理**：`enqueueRemainingParts` 仅登记 generation 与 `enqueueFront`，不进时间线；下一 part 由 Owner `playPlaybackPartOffset(1)` 发起新 `playPlan` 消费对应 `entry:partIndex` 预载键。
- **预算数值关系（C2）**：executor 预算 = `min(lineDeadlineMs, requestDeadlineMs) - 600L`，预检 `preflightDeadlineMs = min(lineDeadlineMs + 1_500L, requestDeadlineMs)`，follower 等待对齐该值；默认 resolveBudget 8s 时请求 deadline 8000ms，预检最多借用至请求总预算内。
- **C3 快速补全**：`resolveUsingAggregatePool` 未覆盖 `BACKEND_SUPPORTED_PLATFORMS` 时做 `minOf(1_000L, budget*15/100).coerceAtLeast(400L)` 快速部分收获补全，≥2 后端支持平台或 QQ+Kugou 提前 `transformWhile` 返回，并扣减已耗时间后传给 `totalBudgetMs`。
