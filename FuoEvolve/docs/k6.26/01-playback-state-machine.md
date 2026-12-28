# K6.26 文档 01：播放状态机与队列推进唯一发号方（包 A）

代码提交：`913a98d`（`fix(playback): unify queue advance ownership and bound unavailable recovery`，位于 K6.25 `19e0b67` 之上）。

## 1. 唯一队列推进发号方裁决

- **唯一发号方 = `PlaybackFeatureOwner`**（`feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackFeatureOwner.kt`）。
  - `advanceGuard = UnavailableAdvanceGuard()`（`:107`）；
  - 跨 `playRequestSerial` 保留 `consecutiveFailedAdvances` 与 `visitedQueueEntryIds`（`:789`）；
  - `MAX_AUTOMATIC_UNAVAILABLE_SKIPS = 5`（`:819`），达到上限后停止推进并写诊断 `"advance guard stopped after ... consecutive failed advances"`（`:850`）；
  - `markVisited` / `isVisited` 基于 `fallbackKey(failedTrack.id, occurrenceIndex)` 防绕回（`:800-831`）；
  - 同曲换线 20s 墙钟预算：`startPlayback` 非 `isLineRecovery` 时 `advanceGuard.ensureSameTrackEpisode(logicalId, nowMillis())`（`:446`）；
  - 单曲失败最多换线 `MAX_PROVIDER_FAILOVER_RETRIES = 4`（`:20`、`:725`、`:766`、`:915`）；
  - `recoverPlaybackEngineError` 中 `decision == RETRY_SAME_TRACK && tryFailoverAfterEngineError(...)` 返回 false 时继续流向队列推进；解析阶段 `NO_SOURCE` 允许推进一次但不进同曲换线循环（`:957`）。

- **`FuoPlaybackService` 只做解析装载、时间线维护与幂等 Ended 发布，不自行跳歌或重解析**（`androidApp/src/main/kotlin/org/feeluown/mobile/FuoPlaybackService.kt`）：
  - `plan.requests.firstOrNull()` 装载当前首（`:424`）；
  - `repeatModeToExoPlayer`：单曲循环 `RepeatMode.SINGLE` → `Player.REPEAT_MODE_ONE`，其余 → `Player.REPEAT_MODE_OFF`（`:53-57`），单曲循环不往时间线塞后续 MediaSource（`:440`）；
  - `preloadController.updateLookaheadPlan(plan)` 滚动补预载窗口（`:323`）；
  - `STATE_ENDED` 只幂等发布一次带 `endedQueueEntryId` 的 `Ended` 交上层裁决（`:158`、`:788`），非单曲循环由 `PreloadWindowController` 顺序预载窗口、失败项不占时间线槽位。

- **公共接口落地**：`PlaybackEngine.updateLookaheadPlan`（`PlaybackApplicationContracts.kt:402`）与 `PlaybackRequest.resolveBudgetMs`（`:42`）均已在包 A 落地。

## 2. K6.25 F01~F07 修复状态

| 编号 | 问题 | 状态 | 证据 |
|---|---|---|---|
| F01 | 单曲循环被 Service 塞后续曲目 / 未开 REPEAT_MODE_ONE | 已修 | `FuoPlaybackService.kt:53-57`、`:440`，`PlaybackFeatureOwnerRecoveryIntegrationTest.RepeatMode SINGLE 下失败不自动切到其他曲目` |
| F02 | 队列推进多头（Service 与 Owner 都能跳歌） | 已修 | `FuoPlaybackService.kt:158` 只发 Ended；`PlaybackFeatureOwner.kt:789-857` 唯一推进 |
| F03 | 无源连跳卡死 8s 死寂 | 已修 | `PreloadWindowController` 预载阶段绕开无源项；`advanceGuard` 上限 5 次（`:819`） |
| F04 | 连续 10 首 NO_SOURCE 绕回列表第 0 首 | 已修 | `PlaybackFeatureOwnerRecoveryIntegrationTest.连续 10 首 NO_SOURCE 在 RepeatMode QUEUE 下最多推进 5 次后停止且不绕回第 0 首` |
| F05 | 同曲换线无墙钟上限 | 已修 | `ensureSameTrackEpisode`（`:446`）20s 墙钟；`TIMEOUT 同曲换线总墙钟不超过 20 秒且排除键跨轮累加` |
| F06 | 当前首播完后窗口内失败项占时间线槽位 | 已修 | `PreloadWindowControllerTest.第 2、3、4 首连续预载失败仍继续预载并成功备好第 5 首` 与 K6.26 新增 `预载窗口第2首无源第3首无源第4首可播时当前首不被打断且下一首为第4首` |
| F07 | 迟到错误回调污染后续切歌 | 已修 | `K625PlaybackStateMachineFaultInjectionTest.fault6_连续切歌ABC_旧线路迟到错误回调被丢弃不影响C()` |

## 3. 真实驱动测试证据

- `feature/playback/src/commonTest/kotlin/org/feeluown/mobile/PlaybackFeatureOwnerRecoveryIntegrationTest.kt`（6 项）：真实实例化 `PlaybackFeatureOwner` + `PlaybackQueueCoordinator` + `PlaybackLifecycleCoordinator`，含 `连续 10 首 NO_SOURCE 在 RepeatMode QUEUE 下最多推进 5 次后停止且不绕回第 0 首`（实际推进恰 5 次）、`连续无源中途有一首真实 Playing 后守卫计数清零`、`RepeatMode SINGLE 下失败不自动切到其他曲目`、`TIMEOUT 同曲换线总墙钟不超过 20 秒且排除键跨轮累加`、`lookahead 请求不继承当前曲 excludedBackendKeys 且 updateLookaheadPlan 滚动补充窗口`、`用户暂停后迟到的恢复不得自动播放`。
- `feature/playback/src/desktopTest/kotlin/org/feeluown/mobile/K625PlaybackStateMachineFaultInjectionTest.kt`（7 项）：fault1~fault6 含 `fault3_下一首全源无源_当前首播完自动跳过坏曲目播到再下一首且当前首不报错`、`fault4_无源歌曲点击_解析次数不超过两轮即跳过不循环4轮`。
- `androidApp/src/test/kotlin/org/feeluown/mobile/PreloadWindowControllerTest.kt`（4 项）：真实驱动 `PreloadWindowController` 协程泵，含 K6.26 新增「第 2/3 首无源、第 4 首可播」场景。
- 证据等级：`POLICY_AND_OWNER_STATE_MACHINE_TESTED`（虚拟时间真实驱动 Owner/Service 状态机）；播放器使用 fake engine，不等同物理扬声器出声（`DEVICE_OUTPUT_VERIFIED = NOT_RUN`）。
