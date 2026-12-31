# K6.28 包 B：原唱 ID 覆盖、搜索窗口、冷却半开与纯歌名排序

## B1 QQ ID 饥饿与窄候选池

### B1.1 Ktor 同连接池 QQ 搜索实测（`docs/evidence/k6-28/qq-search-latency.json`）

- 客户端：`createSharedProviderHttpClient()` 同一连接池；
- `client_search_cp` warmup 3303ms，随后 5 次：2332 / 2528 / 2670 / 2781 / 3070 ms（P50 2670，P90 2781），5/5 命中 20 条且 Top1 为晴天 `0039MnYb0qxYhV`；
- 备选 `search_for_qq_cp` 3 次 354 / 35 / 37 ms，但响应仅 97B，`hasDataSongList=false`，不可用。

### B1.2 首屏快出 + 后台迟到补缓存

`StellarWaveProvider.search`（`:219`）不再在追赶窗口结束时 `collector.cancel()`；改为 `launchBackgroundSearchCache`（`:163`）用独立 `SupervisorJob` 启动按规范化查询词去重的 job（`inFlightSearchCacheJobs`，`:132`），最多收集 `SEARCH_COLLECT_MAX_MS = 4_000L`（`:1434`），每个平台结果到达即 `cachePlatformIds` 增量写缓存，迟到 QQ 与首屏 `{kg,kw}` 合并而非覆盖。job 只消费自身 `progressiveSearch(keyword)` 输出，天然防串查询。

### B1.3 窄池同步补全

`resolveDetailed`（`:1005`）用 `countReachableBackendsAndUpstreams`（`:1122`，只统计 priority < 50 的首批主力后端并按 `upstreamKey` 去重）判断初始独立上游数；`< 2` 时进入同步补全：

- `syncEnrichBudgetMs`：有显式 `totalBudgetMs` 时 `min(3600, max(800, totalBudgetMs*55/100))`，默认 8s 时 `min(3600, max(800, totalBudget*45/100)) = 3600ms`；
- **K6.28 修正**：原 2240ms 预算总在 QQ P90 2781ms 前超时，导致 19/30 首只带 `{kg,kw}` 点击；
- 先轮询搜索阶段已发起且仍活跃的后台补缓存 job 的缓存（每 40ms，直到 `earlyReturn` 或 job 结束或预算耗尽），避免重复发 QQ 搜索；若仍不足再用剩余预算 `enrichPlatformIds`；
- 一旦独立上游数 ≥ 2 提前返回开始竞速；`syncEnrichElapsedMs` 从剩余总预算中扣减，至少保留 3s 给竞速。
- 调度器实际使用的 platformIds 记录在 `resolvePlatformIdsDiagnostics`，供 runner 输出 `requestPlatformIdsUsed`（区别于解析后缓存 `coveredPlatforms`）。
- `resolveUsingAggregatePool`（`:381`）的提前返回条件同步改为：独立上游 ≥ 3 或覆盖全部目标平台才提前结束补全。

## B2 冷却半开与失败分类

- `AggregateSchedulerConfig`（`AggregateModels.kt:374-375`）：`failureCooldownThreshold = 3`、`cooldownBaseMillis = 12_000L`。
- `candidates`（`AggregateScheduler.kt:411-470`）：无 active 候选且存在冷却项时，从 `!halfOpenProbed` 中按剩余冷却最短选 **1 个** 半开探测候选并原子置 `halfOpenProbed=true`；`updateHealth` 失败分支复位 `halfOpenProbed=false`（`:845/:856`），成功分支清空健康与冷却。
- `emptyCandidateReason`（`:486`）：全部可用后端冷却时返回 `AggregateFailureKind.RateLimited`（不再伪装 `Timeout`），避免上层触发 20s 同曲重试空转；失败文案带尝试条数与已耗毫秒。

## B3 上游矩阵与优先级

`docs/evidence/k6-28/backend-matrix-probe.json`（2026-12-29T09:01:17Z，quality=320k，间隔 3s，DNS resolver 已安装）：

| backendId | priority 前→后 | 成功/样本 | 成功率 | 延迟 P50/P90 | 失败分类 |
|---|---|---|---|---|---|
| gdstudio-wy | 90→90 | 1/5 | 0.2 | 4322 / 4401 ms | EmptyResult×2, Timeout×2, Success×1 |
| vkeys-v3-tx | 10→10 | 1/5 | 0.2 | 255 / 255 ms | Success×1, NO_VALID_PLATFORM_ID×2, EmptyResult×2 |
| xunhuisi-qq | 20→15 | 3/5（有效 ID 3/3 成功） | 0.6 | 73 / 73 ms | Success×3, NO_VALID_PLATFORM_ID×2 |
| bileizhen-wy | 30→30 | 5/5 | 1.0 | 304 / 546 ms | Success×5 |
| xinghai-wy | 40→60 | 0/5 | 0.0 | 4402 / 4402 ms | Network×1, Timeout×4 |
| xinghai-kg | 10→60 | 0/5 | 0.0 | 4402 / 4402 ms | Timeout×5 |

调整依据：xinghai-kg/xinghai-wy 实测 0/5 全超时/网络错误，降为第二梯队兜底（priority 60）；xunhuisi-qq 有效 ID 3/3 成功且 P50 73ms，升至 15；vkeys 虽成功率仅 0.2 但保留 10 作为 QQ 第二独立上游；bileizhen 5/5 保持 30。`pickDiverse`/候选去重按 `upstreamKey` 去重（`:470`），避免同源重复请求。

### B3.1 2026-12-30 复测矩阵（G9 故障证明证据）

`docs/evidence/k6-28/backend-matrix-probe-1230.json`（2026-12-30T15:09:33Z，quality=320k，间隔 3s，DNS resolver 已安装）：

| backendId | priority | 成功/样本 | 成功率 | 延迟 P50/P90 | 失败分类 |
|---|---|---|---|---|---|
| gdstudio-wy | 90 | 0/5 | 0.0 | 4401 / 4402 ms | Timeout×4, ParseError×1 |
| vkeys-v3-tx | 10 | 0/5 | 0.0 | 214 / 214 ms | EmptyResult×2, NO_VALID_PLATFORM_ID×3 |
| xunhuisi-qq | 15 | 2/5（有效 ID 2/2 成功） | 0.4 | 106 / 106 ms | Success×2, NO_VALID_PLATFORM_ID×3 |
| bileizhen-wy | 30 | 0/5 | 0.0 | 1 / 2 ms | RejectedByPolicy×5（本机系统 DNS 解析 `api.bileizhen.top` 失败，AggregateUrlPolicy fail-closed 拒绝） |
| xinghai-wy | 60 | 5/5 | 1.0 | 509 / 1093 ms | Success×5 |
| xinghai-kg | 60 | 5/5 | 1.0 | 518 / 588 ms | Success×5 |

- 与 12-29 探测（调整依据）对比：xinghai 两后端由 0/5 恢复为 5/5；bileizhen 由 5/5 变为 0/5（本机系统 DNS/安全策略拦截，非代码改动）；vkeys 与 gdstudio 仍 0/5。
- 该复测用于 G9 中 `distinctBackendCount=3 < 4` 的故障证明：12-29 direct-320k 当天 gdstudio-wy 1/5、vkeys-v3-tx 1/5（有效 ID 3/5）、xinghai-wy 0/5；12-30 复测 gdstudio/vkeys/bileizhen 均 0/5。priority 未因 12-30 波动再次调整（保持 12-29 依据）。
- Mode B 兜底解析的 `platformIds` 平台集合与候选后端数已由 `StellarWaveProvider.resolveUsingAggregatePool` 写入 `resolvePlatformIdsDiagnostics`（`StellarWaveProvider.kt:437-442`），`KotlinProviderRepository.aggregatePlatformIdsUsedFor`（`KotlinProviderRepository.kt:256`）只读暴露给 runner 输出（`platformIdsUsed` / `platformIdPlatformSet` / `candidateBackends` / `candidateBackendCount`），不参与业务判定。

## B4 纯歌名排序与身份

- `search` 计算 `hasExplicitArtistAnchor = queryAnchor.artistKeys.isNotEmpty()`（`:258`）；
- 仅显式歌手锚点或条目自身带翻唱注记/版本词时才贴“翻唱”标签（`:294`），纯歌名的自举共识歌手不再给真原唱贴翻唱；
- `rankSearchHits` 在无强歌手锚点时按跨平台分布/版本干净度排序，`rescueOriginalCandidates` 的 `rescueAnchor` 在纯歌名且 Top1 干净时用原始查询锚点（`:272`）；
- 测试：`K628BareTitleOriginalTest`、`K628SearchEnrichmentTest`（含 B5_1 迟到 QQ 补缓存、B5_2 窄池同步补全/快路径/超时不混入翻唱）。
