# K6.29 02 · 调度器半开、首批批次、失败分类与 priority / 轮换

> 对应包 C1/C2/C3（AggregateScheduler 去重首批、半开互斥节流、PreviewOnly 释放、全败确定性汇总、全冷却分类）、C5 后端矩阵与 K6.29-D-3「最近胜出降权」轮换。
> 行号以最终提交 `9e60d8d` 为准。

## 1. 首批按 upstream 去重排序（不再调用 `pickDiverse`）

`AggregateScheduler.candidates(request, requestedQuality)`（`provider/runtime/.../aggregate/AggregateScheduler.kt:482`）：

1. 按 `(degraded, healthPenalty, priority, backendId)` 排序后，按 `spec.upstreamKey` 去重（同一上游只留排序最靠前的一条），不再使用旧的 `pickDiverse` 打散逻辑。
2. 半开名额在 `healthMutex` 内原子获取：`tryAcquireHalfOpenLocked`（`:432-448`）同时检查全池互斥、单后端 `halfOpenInFlight`、冷却未到期时的 `now - lastHalfOpenAtMs >= halfOpenMinIntervalMs`（默认 `8_000ms`，`AggregateModels.kt:399`）；`lastHalfOpenAtMs = -1L` 为「从未半开」哨兵，保证虚拟时钟从 0 起步时仍能放行首次半开。
3. 首批竞速 `runStagedRace`（`:246`）改为 `firstWave = candidates.take(maxConcurrent)`（`:263-264`），后续波次按 `staggerDelayMs=2_000ms` 启动；`maxTotalConcurrent=5` 约束总并发。**D-3 开启后**（见 §7）若存在 `suppressedByRecentWinner`，尾部候选按「新鲜非降级 → 降级 → 被降权」三层依次分波（`:276-291`）。

## 2. 半开状态转移（`halfOpenInFlight + lastHalfOpenAtMs`）

- **获取**：`tryAcquireHalfOpenLocked` 置 `halfOpenInFlight = true, lastHalfOpenAtMs = now`（`:447`）。`requireGlobalSingle=true` 时全池最多 1 个半开在飞（解析全冷却分支与后台 `probeBackend` 共用同一名额，`:384`、`:437`）。
- **释放**：`updateHealth`（`:925`）的**所有分支**都复位 `halfOpenInFlight = false`：
  - 用户关闭来源分支（`:933`）：置 `Disabled` 并复位；
  - `Success`（`:941`）：恢复 `Healthy`、清 `cooldownUntil` 与 `lastHalfOpenAtMs` 只保留（不主动清零）、复位；
  - `PreviewOnly`（`:955-966`）：**只记录失败种类与计数，不增加 `consecutiveFailures`、不设冷却、不改健康状态，但必须复位 `halfOpenInFlight`**，防止试听线路把半开名额永久卡死；
  - `RateLimited`（`:978-994`）：立即 `RateLimited`，冷却至少覆盖 `Retry-After`，复位；
  - 其它失败（`:995-1004`）：连续失败满 `failureCooldownThreshold=3` 进入 `CoolingDown`，退避 `cooldownBaseMillis=12s` 起、指数封顶 `cooldownMaxMillis=300s`，复位。
- **失败后 `lastHalfOpenAtMs` 不清零**：失败路径只更新 `lastFailureAt/cooldownUntil`，保留 `lastHalfOpenAtMs`，避免失败后 `now - lastHalfOpenAtMs` 立刻变大导致 8s 节流窗口内反复硬闯故障上游。
- 全仓已无旧字段 `halfOpenProbed` 的残留（`grep -rn "halfOpenProbed" provider/` 结果为空）。

## 3. PreviewOnly 释放与全败确定性汇总

- **PreviewOnly 归类**：`AggregateFailureKind.PreviewOnly` 表示该线路只返回试听/片段；映射到播放层时与 `EmptyResult / UnsupportedQuality` 一起归入 `NO_SOURCE`（见 `StellarWaveProvider.kt:96-102`），纯试听线路按无源快速跳下一首，不伪装成网络故障；调度层不冷却该后端。
- **全败确定性汇总**（`AggregateScheduler.resolve` `:143-168`）：
  - 预算耗尽且无任何 attempt → `Timeout`；
  - 无 attempt 且预算未耗尽 → `Network`；
  - 全部 kind ∈ `CONTENT_MISSING_KINDS`（`EmptyResult/PreviewOnly/UnsupportedQuality/UnsupportedPlatform` 等）→ `EmptyResult`；
  - 任意 `Timeout` 或预算耗尽 → `Timeout`；
  - 全部 `RateLimited` → `RateLimited`；
  - **`kinds.size == 1 -> kinds.first()`**（`:161`）：所有尝试失败原因完全一致时保留该确定原因（如单线路 `RejectedByPolicy`、单线路 `AuthRequired`、全 `HttpError/ParseError`），不再泛化成 `Network` 丢掉上层依赖的语义；真正混合的失败集合仍统一归 `Network`。
  - **语义影响说明**：对单线路场景，`AggregateResolutionFailure.failureKind` 会保真传到 `PlaybackSourceFailureKind`（例如单线路 `AuthRequired` → `SOURCE_TRANSIENT`、单线路 `RejectedByPolicy` → `SOURCE_TRANSIENT` / 用户关源时 `USER_DISABLED_SOURCE`、单线路 `RateLimited` 仍为 `RATE_LIMITED`），上层的冷却与换源动作按真实原因执行，而不是一律当作 `Network`；混合失败仍按原有 `Network` 处理，不改变多线路下的既有归类。
- **全冷却分类** `emptyCandidateReason`（`:630` 附近）：先区分 `UnsupportedPlatform` 与 `RejectedByPolicy`（用户未允许/已关闭来源）；若全部候选处于冷却，`rateLimited`（任一 lastFailureKind/RateLimited 状态）返回 `RateLimited` +「全部可用线路处于限流冷却中」，否则返回 `Network` +「正在短暂冷却恢复（非限流）」，不把纯冷却伪装成限流或超时。

## 4. 后端池与 priority 守卫

`ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS`（`provider/runtime/.../aggregate/ChineseAggregateBackendPool.kt`）本轮 6 个后端：

| backendId | 平台 | upstreamKey | priority | qualitySupport | disposition |
|---|---|---|---|---|---|
| `xunhuisi-qq` | QQ | `xunhuisi-store` | 10 | 128k/192k（请求 320k 时降级为 192k） | Enabled |
| `gdstudio-wy` | 网易云 | `gdstudio-api-php` | 15 | 128k/192k/320k/flac | Enabled（源站当前 503） |
| `xinghai-kg` | 酷狗 | `xinghai-kxwa-kg` | 25 | 320k | Enabled |
| `vkeys-v3-tx` | 腾讯 | `vkeys-api` | 45 | 320k | Enabled |
| `bileizhen-wy` | 网易云 | `bileizhen-top` | 75 | 128k/320k/flac | Enabled（域名 NXDOMAIN） |
| `xinghai-wy` | 网易云 | `xinghai-kxwa-wy` | 90 | 128k/320k/flac | Enabled |

优先级顺序与守卫 `K628CooldownHalfOpenTest.B5_4_统一后端池优先级与许可状态守卫` 一致：`xunhuisi ≤15`、`gdstudio ≤20`、`xinghaiKg ≤30`、`vkeys ≥40`、`bileizhen ≥70`、`xinghaiWy ≥80`（本轮未改任何 priority，测试通过）。`xinghai-wy` 仅更新 notes 记录 K6.29-D-3 冷却后实测恢复，priority 保持 90。

## 5. 8 样本后端直连矩阵（`docs/evidence/k6-29/backend-matrix-probe.json`）

执行时间 `2026-12-31T08:40:21Z`，quality=320k，直连，DNS 策略已安装，样本 8 首（间隔 2500ms，`sampleSource=live AggregatePlatformSearch top hits`）。`rangeMagicPassBasis` 为调度器预检通过（Range + 音频魔数 + 时长覆盖），非播放设备验证。

| backendId | priority 前→后 | validIdSample | 成功 | Range魔数 | 成功率 | P50/P90 ms | 主要失败 kind |
|---|---|---|---|---|---|---|---|
| gdstudio-wy | 90 → 15 | 8 | 0 | 0 | 0% | 4402 / 4402 | Timeout 5, ParseError 3（HTTP 503 HTML） |
| vkeys-v3-tx | 10 → 45 | 4 | 0 | 0 | 0% | 101 / 489 | NO_VALID_PLATFORM_ID 4, EmptyResult 4 |
| xunhuisi-qq | 15 → 10 | 4 | 4 | 4 | 100% | 119 / 201 | NO_VALID_PLATFORM_ID 4, Success 4 |
| bileizhen-wy | 30 → 75 | 8 | 0 | 0 | 0% | 1 / 2 | RejectedByPolicy 8（DNS 无解析 → safeUrl=null） |
| xinghai-wy | 60 → 90 | 8 | 0 | 0 | 0% | 0 / 203 | RateLimited 7, Timeout 1 |
| xinghai-kg | 60 → 25 | 8 | 0 | 0 | 0% | 4401 / 4402 | Timeout 7, RateLimited 1 |
| gdstudio-wy（control flac br=740） | — | 8 | 0 | 0 | 0% | 412 / 1716 | EmptyResult 7, Timeout 1 |

- 该轮测得的是**上游日间波动 + 前期并发探测限流**时的快照：xinghai 两个后端当时为 429/超时，`vkeys` 因中文错误页 `/ quality=8` 进入 `EmptyResult`，`bileizhen` 全部被 DNS 策略拒绝且 `rejectedByPolicyReasons` 有值（属策略正确拒绝而非假阳告警）。
- 矩阵之后第 3 步在**停止并发、冷却 10–15 分钟后串行单探**（见 `build/k6-29-xinghai-probe.txt`）：`xinghai-kg` 晴天 HTTP=200 1.095s 返回 320k；`xinghai-wy` 告白气球 HTTP=200 1.069s；`xinghai-kg` 七里香 HTTP=200 0.895s——证明之前 4.4s Timeout / 429 主要来自同 IP 并发限流，而不是 4.4s 截断过短，因此未放宽超时。
- `vkeys-v3-tx` 顺带试其它 quality：`quality=8` 返回 HTTP 500 2.07s（新错误页 `Circular dependency detected while trying to resolve entry 'Workerman\Mqtt\Client'...TencentCookieStore`），`quality=4` 超时 25s 无响应，确认是服务端故障而非参数问题。
- `bileizhen-wy` 域名 `api.bileizhen.top` 系统 `getaddrinfo` NXDOMAIN（`gaierror 11001`），未改 DNS/SSRF 门禁，仅标注暂不可用。
- `gdstudio-wy` 源站 Cloudflare 503（HTML），非 `br/exhigh` 参数问题，未继续调参。

## 6. 实时 `reachableUpstreamKeys` 窄池统计

`AggregateScheduler.reachableUpstreamKeys(request)`（`:578`）在 `healthMutex` 内基于**同一健康快照**计算：仅统计 `sourceId` 匹配、平台 ID 可匹配、`ResolveUrl` 能力、`disposition==Enabled`、未被用户禁用、且通过 `reachable` 判定（健康或冷却已到期可半开，或冷却中满足 `!halfOpenInFlight` 且 8s 间隔达标）的 `spec.upstreamKey`。`StellarWaveProvider.kt:1379` 调用它做窄池统计，与 `candidates()` 使用同一冷却/半开口径，不会出现「窄池说有源、调度器却全拒绝」的口径漂移。

## 7. K6.29-D-3「最近胜出降权」轮换（`recentWinnerSpreadWindowMs`）

**动机**：d3 轮（QQ 搜索修复后）冷启动 30/30、Range 30/30、P50 528/P90 639、tx 30/30、切源 8/8，但 320k 档非降级活源只剩 `xinghai-kg`（`gdstudio` 503、`vkeys` 500），导致 `xinghai-kg` 胜出 22/30 = 0.733 > G9③ 0.70（A 验算器 `EXIT=4`，仅 `maxWinnerShareOk=false`）。

**实现**（不改 priority、不改测试守卫）：
- `AggregateSchedulerConfig.recentWinnerSpreadWindowMs: Long = 0L`（默认关闭，保持旧确定性排序与单测语义，`AggregateModels.kt:400-405`）。
- `AggregateScheduler` 新增 `lastWinnerAt: LinkedHashMap<String, Long>`（`:67-68`）并在 `resetHealth()` 清空（`:96`）；仅当地址通过安全校验并真正胜出时写入（`:184-189`）。
- `candidates()`（`:550` 附近）：窗口内（>`recentWinnerSpreadWindowMs` 前胜出）的非降级后端标记 `suppressedByRecentWinner = true` 并排到所有新鲜非降级候选与降级候选之后；若所有候选均被降权（如只剩单源）则退回原序不空池。
- `runStagedRace`（`:276-291`）：存在降权候选时，首批之后按「新鲜非降级 → 降级 → 被降权」分层分波，使上一首胜出的源在下一首不再抢跑；窗口 5.5s 覆盖冷启动相邻歌曲 3s 间隔 + 解析耗时。
- `StellarWaveProvider.schedulerConfig` 开启 `recentWinnerSpreadWindowMs = 5_500L`。

**实测**（`cold-start-direct-320k-d4.json`，09:53:22Z 启动，`BUILD SUCCESSFUL in 5m 42s`）：

| 指标 | d3（无轮换） | d4（D-3 轮换） |
|---|---|---|
| coldResolveSuccess | 30/30 | 30/30 |
| Range64K | 30/30 | 30/30 |
| clickToPayload P50 / P90 / Max | 528 / 639 / 1367ms | 514 / 676 / 1359ms |
| Top1 严格原唱 | 30/30 | 30/30 |
| 胜出分布 | xunhuisi-qq 6 / xinghai-kg 22 / xinghai-wy 2 | xunhuisi-qq 13 / xinghai-kg 12 / xinghai-wy 5 |
| distinctBackendCount | 3 | 3 |
| maxSingleBackendShare（分母=胜出数 30） | 0.7333（>0.70 未过） | 0.4333（≤0.70 过） |
| switchSuccess | 8/8 | 8/8 |
| txCached / txUsed | 30/30 / 30/30 | 30/30 / 30/30 |

A 验算器 `rescore-coldstart --require-mode-a-pass`：d4 **EXIT=0**，`allCheckedPass=true`，`top1Pass/rangePass/emptyAttemptPass/latencyPass/diversityPass/maxWinnerShareOk/txPass/switchPass/summaryConsistent` 全 true（`build/k6-29-verify/rescore-d4.json`）。副作用说明：轮换使降级 192k 的 `xunhuisi-qq` 胜出占比升到 13/30（43%），但 `xinghai-kg` 与 `xinghai-wy` 合计 17/30 为 320k，且 `distinctBackendCount=3` 仍满足 G9②；这是用真实多源轮换换来的多样性，不是伪造或放宽阈值。

## 8. B7 `kw` 探索结论

- 冷启动 30 首中 `kuwoIdCoverageRate=29/30`（`cold-start-direct-320k-d4.json`），即酷我 ID 覆盖充足。
- 但当前 `UNIFIED_BACKEND_SPECS` 中**没有任何消费 `AggregatePlatform.Kuwo` 的后端**，探索新 kw 上游需要额外服务端可用性与许可核验，本轮时间用于修复 `tx` 迟到、QQ 搜索端点与多源轮换门禁，**未接入 kw 后端、未产出 `kw-backend-probe.json`**；这是未完成探索，不是已达成项。若后续要接 kw，必须走完整的 HTTPS/SSRF/DNS 策略与 `AggregateUrlPolicySecurityTest` 门禁。
