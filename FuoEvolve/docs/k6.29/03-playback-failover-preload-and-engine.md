# K6.29 03 · 播放失败透传、跨源 failover、预载与引擎队列

> 对应包 A1~A5：来源失败结构化透传、跨 Provider failover 单一总预算与并发 ≤2 替换、替换身份门禁、预载 URL 过期与 generation 门禁、引擎 pending 队列合并与循环模式命令。
> 行号以最终提交 `9e60d8d` 为准。

## 1. 失败结构化透传链路

```
AggregateScheduler.resolve → AggregateResolutionResult.Failure(AggregateFailureKind, message, attempts)
        └─ StellarWaveProvider.resolveDetailed → AggregateResolutionFailure
                └─ AggregateResolutionFailure.toPlaybackSourceResolveException()   (StellarWaveProvider.kt:95-129)
                        → PlaybackSourceResolveException(reasonKind: PlaybackSourceFailureKind, retryAfterMs, safeMessage)
                                └─ KotlinProviderRepository / CrossProviderPlaybackFailover 原样上抛
                                        └─ Throwable.toPlaybackErrorKind() (PlaybackErrorClassification.kt:179)
                                                → PlaybackErrorKind → FeatureOwner / 队列恢复策略
```

- 映射函数 `AggregateResolutionFailure.toPlaybackSourceResolveException()`（`provider/stellarwave/.../StellarWaveProvider.kt:95`）只生成**固定脱敏中文文案**，不拼接域名/URL/签名参数；`SafeMessage` 与 `retryAfterMs` 分别承载用户文案和 `Retry-After` 秒数解析。
- `KotlinProviderRepository` 与 `CrossProviderPlaybackFailover` 只透传异常对象（不吞成 `null` 或重包装为通用错误），`CrossProviderPlaybackFailover.tryOne` 捕获后先 `recordFailure(error)` 记入 attempt，再按类型决定是否继续探测。
- `Throwable.toPlaybackErrorKind()`（`feature/playback/.../PlaybackErrorClassification.kt:179`）**先全链扫描 `PlaybackSourceResolveException`**（`while` 遍历 `cause`，`:183-191`），避免外层 `CrossProviderPlaybackFailure` 抢先塌缩成 `NO_SOURCE`；之后才按 `PlaybackResolveTimeoutException` / `TimeoutCancellationException` / `CrossProviderPlaybackFailure` 等归类。

### `AggregateFailureKind` → `PlaybackSourceFailureKind` → `PlaybackErrorKind` 完整映射表

| `AggregateFailureKind` | `reasonKind`（StellarWaveProvider.kt:96-116） | `PlaybackErrorKind`（PlaybackErrorClassification.kt:185-188） | 队列/恢复语义 |
|---|---|---|---|
| EmptyResult | NO_SOURCE | NO_SOURCE | 无完整音源，快速推进下一首 |
| PreviewOnly | NO_SOURCE | NO_SOURCE | 纯试听线路等同无源跳过，不冷却后端 |
| UnsupportedQuality | NO_SOURCE | NO_SOURCE | 同上 |
| UnsupportedPlatform（用户关源/未允许） | USER_DISABLED_SOURCE | NO_SOURCE | 禁止自动跨源重开，提示去设置开启 |
| UnsupportedPlatform（非关源） | NO_SOURCE | NO_SOURCE | 无源推进 |
| RateLimited | RATE_LIMITED | RATE_LIMITED | 全局限流不连跳烧歌单，稍后重试 |
| Timeout / Network / HttpError / AuthRequired / ParseError / RejectedByPolicy / Cancelled / Unknown | SOURCE_TRANSIENT（若 message 含「用户已关闭/未允许启用」则 USER_DISABLED_SOURCE） | TIMEOUT / NO_SOURCE | 有限换线，不伪报「无源」连跳 |
| `CrossProviderPlaybackFailure(overallBudgetExceeded=true, 含 EXCEPTION)` | —（不经 AggregateFailureKind） | TIMEOUT | 总预算耗尽且确有异常时按超时 |
| `CrossProviderPlaybackFailure` 其它 | — | NO_SOURCE 等（按 attempts 归类，见 `:196` 起） | 由 Owner 依队列策略推进 |

`AggregateFailureKind.toPlaybackErrorKind()` 相关新增/修改行为由 `K629FailureMappingClosureTest` 等单测覆盖（包 A 单测计数见 `docs/k6.29/04-verification-report.md`）。

## 2. 跨源 failover 单一总预算与并发 ≤2 替换

`feature/playback/.../CrossProviderPlaybackFailover.kt`：

- **单一总预算**：`resolveWithCandidates`（`:102`）若 `overallBudgetMs > 0`（默认 `9_000ms`，`:94`）整体包在 `withTimeoutOrNull(overallBudgetMs)`（`:117-133`）内；`CancellationException` 单独 `catch` 后原样上抛（`:134-137`），用户停止/取消不被误判为预算超时；预算耗尽后抛出 `CrossProviderPlaybackFailure(attempts, currentFailure, overallBudgetExceeded = true)`（`:155-159`）。
- **单候选超时对齐**：`perCandidateTimeoutMs` 新默认值 `8_500ms`（`:89`），在 `tryOne` 中用 `withTimeoutOrNull(perCandidateTimeoutMs)` 包住 `resolveOne()`（`:219-224`），超时抛 `PlaybackResolveTimeoutException`；`<=0` 仅供虚拟时钟测试关闭该上限。
- **并发 ≤2 替换**：`raceSearchedCandidates(candidates)`（`:278`）最多 2 轮（`take(2)`、`drop(2).take(2)`），每轮 `coroutineScope { round.map { async { tryOne(it) } } }`（`:282-283`）并发竞速，先出真实 payload 者胜出，其余在飞 `cancel()` 并 `join()` 回收（`:296-297`）；绝不串行累加 `N×6s`。
- **替换身份门禁** `isStrictSearchCandidate(original, candidate)`（`:332`）：
  - 拒绝同 id、非 `Provider` 来源、`isPreviewLike`、`isReplacementCompatible` 不通过者；
  - 对普通来源调用 `TrackIdentityAnchor.fromTrack(original)` 后要求 `anchor.isBindable(...)` **且** `match.titleMatched && !match.versionConflict && !match.isCoverMismatch`（`:338-341`）——翻唱/DJ/Live/错标题/试听不能靠更快响应抢跑；bilibili 仅保留既有显式例外。
- **全局限流/用户关源短路**：`tryOne` 内识别到 `RATE_LIMITED` 或 `USER_DISABLED_SOURCE` 直接 `throw structured`（`:254-263`），不继续跨源探测，避免绕过用户设置或撞同一批限流后端。

## 3. 预载、URL 过期、先登记后预热与 generation

`androidApp/.../PlaybackPreloadRegistry.kt` 与 `FuoPlaybackService.kt`：

- `PlaybackPreloadRegistry` 维护 `generationByKey`（`:27`），`registerWindow` 记录 key → generation/token（`:41-45`）；`onReady(token, activeGeneration, request, prepared)`（`:53`）和 `onPreloadFailed`（`:64`）只接受 `generationByKey[key] == activeGeneration` 的当前代际回调，旧 generation 迟到回调直接返回 `false` 丢弃。
- **过期键清理** `pruneExpiredKeys()`（`:179`）：按 `isPreloadUrlExpired(url, now)` 移除已过期 URL 的预载成果，避免复用过期的签名 URL；回调注入 `urlExpired = { prepared -> isPreloadUrlExpired(prepared.payload.url) }`（`FuoPlaybackService.kt:75`）。
- **`isPreloadUrlExpired`**（`:217`）解析 URL query 参数，`expiryKeys = setOf("expires", "expire", "exp", "deadline")`（`:222`），支持秒/毫秒启发式判断是否已过期；无参数返回 `false`（不误杀无过期时间的 URL）。
- **先登记后预热**：`FuoPlaybackService` 预载 `onReady`（`:94-112`）先在主线程 `preloadRegistry.onReady(...)` 登记并发布状态（`:100-106`），随后才仅对预载窗口前 2 首触发短预算字节预热 `warmupPreloadBytes(prepared)`（`:108-111`），保证预热不会把预载可见性拖延 0~2s，且预热失败不否定预载成功。
- **`ExpiredUrlRefreshGate` 多 generation**（`:270-280`）：`shouldRefresh(generation, kind, statusCode)` 只对 HTTP 401/403 且 `kind` 符合的下载失败放行；`refreshedGenerations` 集合按 generation 记录，同一 generation 每首最多强制重解析 1 次（第二次失败直接发布 Error 交 Owner），新 generation 到来时可再次获得一次刷新额度；提供按活跃代际清理旧记录的方法防止集合无限增长且不误清当前代际。
- `FuoPlaybackService.isPreloadUsableFor(prepared, request)`（`:136-142`）同时校验 `!isPreloadUrlExpired(...)` 与起播位置/替换选择/排除集合匹配，过期或不匹配即不复用，回落到重新解析。

## 4. 引擎 pending 队列合并与循环模式命令

`androidApp/.../AndroidNativeAudioEngine.kt` + `PlaybackControlCommandQueue.kt`：

- 统一入口 `sendControlCommand(action, args)`（`AndroidNativeAudioEngine.kt:475`）：经 `MediaController.sendCustomCommand` 下发；`controller` 未连接时先 `connectController()` 并入队 `pendingControlCommands`（`:476-491`），不再走 `context.startService`。
- **合并规则**（`PlaybackControlCommandQueue.merge`，`:14-37`）：
  - 新 `ACTION_PLAY` 入队时先清除所有旧 `PLAY/PAUSE/STOP/RESUME`（`:24-28`），防止旧暂停把新点播的歌停掉；
  - 其它命令按 `action` 去重、只保留最新一条参数（循环模式/窗口更新等后发覆盖先发，`:29-31`）；
  - 队列总长度上限 `MAX_PENDING_COMMANDS = 8`，超出丢最旧项（`:12`、`:33-35`）。
- **flush**（`:509-516`）：controller 连接成功回调里 `flushPendingControlCommands()`，先在锁内取快照并清空，再逐条重发，避免发送过程中重入导致 CME/重复发送。
- `pause`/`resume`/`stop` 在 controller 已连接时直接走对应通道（`:301`、`:333`、`:350`），未连接时进入上述去重队列，重复调用同动作不会堆积多条。
- **循环模式命令**：`AndroidNativeAudioEngine.setRepeatMode(repeatMode)`（`:389-391`）下发 `FuoPlaybackService.ACTION_SET_REPEAT_MODE` 并携带 `EXTRA_REPEAT_MODE`；`FuoPlaybackService` 中 `CONTROL_SESSION_COMMANDS`（`:1286-1294`）包含该自定义 action，`onCustomCommand` 分派到 `ACTION_SET_REPEAT_MODE` 分支（`:410`）同步设置 `ExoPlayer.repeatMode` 并发布状态；重复设置同一模式幂等（只做状态同步，不重启播放，不改变当前 track/position）。
- `playPlan` 装载时与 `publishPlaybackState` 也同步 `player.repeatMode`（`FuoPlaybackService.kt:59` 注释列出的赋值点），保证 Service 与 Engine 两侧循环状态一致。

## 5. 相关单测与证据

- `feature/playback/src/commonTest/.../CrossProviderPlaybackFailoverTest.kt`：覆盖总预算、并发 ≤2、`isBindable` 门禁、`RATE_LIMITED`/`USER_DISABLED_SOURCE` 短路。
- `androidApp` host/JVM 单测覆盖 `PlaybackControlCommandQueue.merge` 规则与 `ExpiredUrlRefreshGate` 多 generation；`provider/stellarwave/.../K629FailureMappingClosureTest.kt` 覆盖映射闭环。
- 实际 tests/failures 计数、XML 路径与门禁窗口以 `docs/k6.29/04-verification-report.md` 及 `docs/evidence/k6-29/gate-xml-check.json` 为准。
