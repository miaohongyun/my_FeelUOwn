# K6.29 01 · 搜索、身份与版本锚点、URL 安全策略

> 对应包 B（搜索词表/排序/锚点/救援/并发搜索/窄池）与包 C4/C5（URL 策略详细分类、bileizhen 预算），以及 K6.29-D 阶段对点击解析预算与 QQ 搜索端点的根因修复。
> 所有行号以最终提交 `9e60d8d` 为准，文件路径相对仓库根目录。

## 1. 版本词表与括号处理（`core/model/.../SongVersionMatch.kt`）

- 版本判定统一入口 `SongVersionMatch.kindsOf(...)`（`:40`、`:58`），输入为标题/专辑等文本，输出 `Set<SongVersionKind>`。
- **英文标记**：`REMIX` 等的 `latinWord("dj")`（`:248`）按拉丁词边界匹配，避免误伤含 `dj` 子串的普通英文词。
- **中文尾缀**：`trailingCjkMarker(...)`（`:195`）只匹配「紧贴文本末尾的完整中文标记」，不再对标题中部做子串命中。
- **括号内变体**：`BRACKET_VARIANT_INNER_KEYWORDS`（`:208`）仅收「女声 / 男声 / 童声」这类裸修饰词，且**只从标题剥离、不单独判为 `VERSION_VARIANT`**，防止把正常原唱歌名误伤成翻唱；`MEDIA_SUFFIX_KEYWORDS`（`:211`）覆盖常见媒体后缀（如 伴奏/纯音乐/铃声等）用于识别非正片音源。
- **`VERSION_VARIANT` 词表**（`:311` 起）：只收带「版」的完整后缀（女声版/男声版/童声版/温柔女声版/温柔男声版/深情版/催泪版/和声版等）；**「完整版」永不入表**（`:311` 注释明确：它通常代表完整录音而非变体）。
- **专辑名不参与版本冲突**：`TrackIdentityAnchor` 判定可绑定时只对标题调用 `SongVersionMatch.kindsOf(title)`，不把专辑名纳入版本 kinds，避免 e.g. 专辑名含「Live」把录音室原唱误杀。

## 2. 严格标题与身份锚点（`core/model/.../TrackIdentityAnchor.kt`）

`isBindable(...)`（`:155`）是防止串歌的最后底线，K6.29 全程**未放宽**：

1. `strictTitleScore(candidateTitle)`（`:203`）对规范化后的标题做严格评分（`:164` 阈值 `< 0.45` 直接拒绝）；子串/别名只作为低分保守兜底，不替代严格相等。
2. **版本锚点**：目标标题 kinds 与候选标题 kinds 冲突时拒绝（只查标题，不查专辑）。
3. **歌手交集**：目标歌手与候选歌手必须有规范化交集（含括号艺名归一），防止同名不同歌手顶替。
4. **时长门禁**：`max(3_000ms, 2%)` 容差，缺失时长不通过。
5. **合辑/试听剔除**：合辑拼盘与 PreviewOnly 不进入可绑定集合。

`AnchorMatchResult` 保留结构化字段（strictTitleMatch / artistMatch / versionKinds / rejectionReason 等），调用方用字段判断，禁止对 reason 字符串做 `contains` 业务判断。

## 3. 纯歌名与显式歌手 tier/打分、救援与并发搜索

- `StellarWaveProvider.rankSearchHits(...)`（`provider/stellarwave/.../StellarWaveProvider.kt:677`）：
  - 显式歌手（`title_artist`）与纯歌名（title-only）分 tier；纯歌名按**标题严格相等优先**，其次歌手完整度、版本干净度、时长接近度综合打分；`referenceDurationMs` 取自全局候选时长中位数，避免个别异常时长拉偏。
  - 版本变体/试听/合辑在排序阶段即扣分降权，Top1 仍走 `isBindable` 最终复核。
- **救援条件** `rescueOriginalCandidates(...)`（`:820`）：仅当主流程 Top1 不满足严格原唱/时长门禁时触发，用标题+歌手再取候选，救援候选仍必须通过同一 `TrackIdentityAnchor.isBindable`，不绕过任何门禁。
- **并发搜索缓存 `InFlightSearchCache`**（`:207-281`）：由 `MutableStateFlow<List<PlatformSearchOutcome>>`（`:210`）承载，后台唯一生产者写入累计结果，多个消费者各自轮询/subscribe 快照拿到**全量**结果；不再用 `Channel`（锁包 `receive()` 仍是抢消息，多消费者会各拿一部分）。
- **补全最佳匹配** `enrichPlatformIds(...)`（`:1403`）：跨平台补 ID 时逐平台取最佳候选（标题严格分 + 歌手交集 + 时长接近度），并记录 `PlatformEnrichmentDiagnostic`（query / hitCount / bindableByPlatform / topRejectionReason / elapsedMs / timedOut）。
- **窄池实时统计** `reachableUpstreamKeys(request)`（`AggregateScheduler.kt:578`，调用点 `StellarWaveProvider.kt:1379`）与 `candidates()` 使用同一健康快照与冷却口径，只把当前可达的 upstreamKey 计入窄池。

## 4. 点击解析预算与 QQ 搜索端点修复（K6.29-D-2）

现象：冷启动中 `tx` 经常「搜得到但解析发起瞬间没进 `requestPlatformIdsUsed`」，或同步补全被 QQ 搜索拖满 2.6s 超时。

根因与修复（`StellarWaveProvider.kt`）：

| 根因 | 修复 |
|---|---|
| 同步补全给第二查询词硬预留 `MIN_SECOND_QUERY_BUDGET_MS=1200ms`，主词只剩 ~800ms | `enrichPlatformIds` 每个查询词拿 `remaining = deadline - now` 全额预算（`:1435`），只有主词产出绑定结果且剩余 ≥ `MIN_SECOND_QUERY_BUDGET_MS` 才跑第二词（`:1438`）；主词可吃满 ~3s |
| 等待后台 `inFlightJob` 可能耗光预算 | 挂起等待上限 `SYNC_INFLIGHT_WAIT_CAP_MS=400ms` 且受真实 deadline 约束（`:1294`），超时立即走同步补全 |
| `maxOf(500L, hardDeadline - now)` 在预算耗尽时硬塞 500ms 击穿外层 deadline | 扣掉 `SCHEDULER_BUDGET_GRACE_MS=300ms` 后的剩余 ≤0 时，记录 `raceReserveViolated=true` 并以 `Timeout` 直接退出竞速（`:1325-1333`），不再静默抬高预算 |
| `TrackIdentityAnchor.isBindable` 严格绑定门禁 | **未放宽**（见 §2） |
| 诊断不可见 | `PlatformEnrichmentDiagnostic.elapsedMs/timedOut` 导出到冷启动 JSON 每首 `enrichmentDiagnostics[]`，区分「搜不到/被门禁拒/被预算截断」 |
| QQ 搜索慢导致 tx 覆盖低 | `c.y.qq.com/soso/fcgi-bin/client_search_cp` 实测 DNS+TLS 2.3s、服务端 5s 后 HTTP 500 空包（`build/k6-29-qq-probe.txt`）；换同域 `search_for_qq_cp` 并带 `Referrer: https://y.qq.com/`（`AggregatePlatformSearch.kt`），0.3s 返回 HTTP 200 同结构 `data.song.list[]`；不带 Referer 则 `禁止跨域访问 -10001`，仅 UA 无效 |

修复后 d3 轮冷启动（`cold-start-direct-320k-d3.json`）：`txCached 30/30`、`txUsed 30/30`、`clickToPayload P50 528 / P90 639 / Max 1367ms`。

## 5. URL 策略与 DNS 失败分类（`provider/runtime/.../aggregate/AggregateUrlPolicy.kt`）

- **HTTPS 升级白名单**：`AUDIO_HTTPS_UPGRADE_HOST_SUFFIXES = listOf(".music.126.net")`（`:61`），`isApprovedAudioUpgradeHost(host)`（`:64`）只接受后缀精确匹配（含 host 非可疑前缀校验）；明文 `http` 仅对该白名单升级为 `https`（`:162`），其余明文 http 一律拒绝。绝不添加 `.com`/`.cn` 等泛化顶级域，也不做任意 http 放行。
- **详细校验** `validateOrUpgradeAudioUrlDetailedWithDns(rawUrl)`（`:185`）返回 `AudioUrlPolicyCheck(safeUrl, reason, failureKind)`：
  - 解析失败/非 http(s)/危险目标 → `RejectedByPolicy`（`:190`）；
  - 白名单升级或无需 DNS → `safeUrl=upgraded, reason="ok"`（`:196`）；
  - DNS 超时或空结果 → `failureKind = AggregateFailureKind.Network`、**`safeUrl = null`**（`:197`）；
  - DNS 解析到私网/回环/保留地址 → `RejectedByPolicy`、`safeUrl = null`（`:202-204`）；
  - 整套逻辑 fail-closed：任何不确定结果都**拒绝访问**，`validateOrUpgradeAudioUrlWithDns`（`:175`）只是返回 `detailed.safeUrl` 的薄委托。
- **DNS 策略原子替换**：`AggregateDnsPolicy` 不可变（`:14`），仅能通过 `installDnsResolver`（`:115`）安装、`currentDnsPolicy`/`restoreDnsPolicy` 读取/恢复；离线单测默认不装解析器，生产组合根与联网 Runner 显式安装；单次解析总耗时受 `policy.timeoutMs` 封顶（`:252-276`）。
- **`AUDIO_HTTPS_UPGRADE_HOST_SUFFIXES` 证明无安全降级**：`AggregateUrlPolicySecurityTest` 原有断言全部未改、全部通过；新增 `.music.126.net` 只覆盖经实测的网易云官方音频 CDN，升级后仍走同一私网/DNS 校验，不存在「为了通过率放行 http 或私网」的路径。
- **`resolveBileizhen` 详细失败分类与 `BILEIZHEN_TOTAL_BUDGET_MS` 封顶**：bileizhen 域名系统 `getaddrinfo` 返回 NXDOMAIN（`gaierror 11001`），现表现为 `RejectedByPolicy`（DNS 失败/无解析结果，且 `safeUrl=null`），总预算封顶避免它拖慢整轮竞速；未为它改 DNS 策略或放宽 SSRF 门禁。

## 6. 本轮证据索引

| 证据 | 路径 |
|---|---|
| 8 样本后端矩阵（含 gdstudio/vkeys/xunhuisi/bileizhen/xinghai） | `docs/evidence/k6-29/backend-matrix-probe.json` |
| QQ 搜索端点实测 | `build/k6-29-qq-probe.txt` |
| 冷启动 d2/d3/d4 | `docs/evidence/k6-29/cold-start-direct-320k-d2.json` / `-d3.json` / `-d4.json` |
| A 验算器重评分 | `build/k6-29-verify/rescore-d2.json` / `-d3.json` / `-d4.json` |
