# K6.25 包 B：预算化阶梯并发、音质映射、直解 fallback 与防试听预检

> 基线 `452dc0244afe099c069399dda32aba28e80b2484`，分支 `work/android-community-discovery`。

## 1. 统一底座与直解 fallback（不重搜关键词）

- 直通门面 `ChineseBackendFallbackResolver`（`playback/api/.../PlaybackContracts.kt:140`）：
  ```kotlin
  suspend fun resolveUsingAggregatePool(
      track: MusicTrack, excludedBackendKeys: Set<String>,
      qualityPolicy: String, startPositionMs: Long = 0L, budgetMs: Long = 0L,
  ): PlaybackPayload?
  ```
  由 `StellarWaveProvider` 实现（`resolveUsingAggregatePool` `:179`），已写入 `KotlinProviderRepository.resolveTrackExcluding`。
- `KotlinProviderRepository` 仅在 `sourceId in AGGREGATE_FALLBACK_SOURCE_IDS = setOf("netease", "qqmusic")` 且主聚合源启用时触发 fallback；直接用 `track` 自带的平台 ID（`knownPlatformId`，`:221`）走主聚合后端池，**不重搜关键词**，并捕获非取消异常避免污染跨源候选。
- `DEFAULT_SEARCH_TIMEOUT_MILLIS = 6_000L` 消除 4.5s < 5.5s 超时倒挂；`PlaybackSmartReplacementPolicy` 的 `perCandidateTimeoutMs = 6_000L` 统一跨源候选超时（旧 shared fixture 在 `runTest` 虚拟时钟 + MockEngine 下设 `0L` 避免误触发）。

## 2. 8s 总预算阶梯并发取代 32s 串行尾巴

文件：`provider/runtime/.../aggregate/AggregateScheduler.kt`、`AggregateModels.kt:357`

- `AggregateSchedulerConfig(maxConcurrent=3, staggerDelayMs=2000L, maxTotalConcurrent=5, totalBudgetMs=8_000L, preflightTimeoutMs=2_500L)`；`AggregateResolveRequest.totalBudgetMs` 为 0 时用配置默认。
- `runStagedRace`（`:217`）分 `firstWave` / `secondWave` / `restWave` 三批，`pickDiverse` 先按平台多样性各取 1 个再补足；非末批等待 `staggerDelayMs` 内 `winner` 或 `waveFailed` 任一就绪即推进下一批，末批等待至 `deadline`；`lengthUnverified` 作为 soft winner 在阶梯耗尽后才返回。
- **in-flight 取消波及修复**：`waiterJobs` 保存每批等待协程句柄，胜者出现或预算耗尽后只 `cancel()` 等待协程，让 `coroutineScope` 立即返回而不等挂起串行尾巴；共享 in-flight leader 运行在独立 `SupervisorJob` 作用域（`invoke` `:528`），由订阅者 `waiters` 计数独立决定是否取消上游，follower 不被波及；`attempts` 由各订阅者独立写入，避免 loser 污染胜者或并发写 `ArrayList`。
- **失败类型保留**：`runStagedRace` 全失败返回 null 时，若预算未耗尽则取 `attempts` 最后一个真实 `failureKind`（`RateLimited`/`RejectedByPolicy`/`AuthRequired`/`PreviewOnly` 等），不再一律报 `Timeout`。

## 3. 默认音质映射与 FLAC 防假无损

- 新装默认：`DEFAULT_WIFI_AUDIO_QUALITY_POLICY = AudioQualityPolicy.High`、`DEFAULT_CELLULAR_AUDIO_QUALITY_POLICY = AudioQualityPolicy.High`（`playback/api/.../PlaybackContracts.kt:52`），即 320k 优先而非「最高可用（FLAC）」；已持久化显式选过音质的老用户不受影响。
- 策略 → 请求参数映射（`AggregateScheduler.normalizePolicy` `:771`、`normalizedQualityFor` `:786`）：

| AudioQualityPolicy | label | policy | 后端请求档 |
|---|---|---|---|
| Highest | 最高可用 | `>>>` | `flac` |
| High（默认） | 高音质 | `hq<>` | `320k` |
| Standard | 标准音质 | `sq<>` | `192k` |
| Low | 省流量 | `lq<>` | `128k` |

- **FLAC 防假无损**：`runBackendOnce` 预检通过但 `isLosslessClaim && check.container != "flac"` 时降级 `declaredQuality="320k"`、`isLosslessClaim=false`、bitrate 夹到 ≤320；`assessQuality` 对 `lengthUnverified` 不给 `MetadataVerified`。单测 `K6_25 声称无损但预检容器非 flac 时降级为 320k 且不给无损标签` 与 `K625StellarWaveIdentityAndFallbackTest.声称FLAC但预检为MP3头时降级为320k且不标无损`。

## 4. 预检防 30s 试听

文件：`provider/runtime/.../aggregate/StreamPreflight.kt`

- `KtorStreamPreflightProbe.probe(url, headers, expectedDurationMs)` 三参重载（默认回退两参）：magic 检测（`detectAudioContainer`：`ID3`/`0xFF Ex` → mp3、`fLaC` → flac、`ftyp` → m4a、`OggS`、`RIFF...WAVE`、`#EXTM3U`）、`Content-Range` 总长 `parseContentRangeTotal` 对比期望时长；期望时长 ≥60s 且总长已知时 `estimatedBps = totalBytes * 8_000 / expectedDurationMs < 32_000` 判拒绝（疑似 30s 试听）。
- 透出 `contentRangeTotalBytes` / `lengthUnverified` / `estimatedBitrateKbps`；chunked 无长度响应标记 `lengthUnverified` 并降低调度优先级，不伪造完整长度。
- 单测：`StreamPreflightProbeTest.kt`（5 用例）。

## 5. 真实网络后端直连实测表（直连 320k 主测，30 首主测 + 6 首边界）

证据：`docs/evidence/k6-25/direct-30x-320k.json`，出口 `117.160.x.x`（显式空代理直连，未被 `HTTP_PROXY`/`HTTPS_PROXY` 劫持；未验证是否为大陆运营商网络）。

分母说明：「喂 ID 数」= 该曲在对应平台 Top10 通过了严格身份门禁并拿到 ID 的次数（主 30 + 边界 6 共 36 首中：网易 ID 24、QQ ID 34、酷狗 ID 16）；解析成功率以喂 ID 样本为分母。延迟 P50/P95 统计「预检通过样本」的单后端解析+预检耗时。

| 后端 | 主平台 | 静态 priority | 喂 ID 数 | 解析成功 | 预检通过 | 预检通过延迟 P50 / P95 | 失败明细 | 全曲解码（样本通过/总数，最大时长差） |
|---|---|---|---|---|---|---|---|---|
| `gdstudio-wy` | 网易 | 10 | 24 | 0 | 0 | -（全部失败） | HTTPError ×15、TimeoutError ×9 | 0（未产出可用流） |
| `bileizhen-wy` | 网易 | 30 | 24 | 24 | 24 | 476ms / 797ms | 仅 12 首无严格身份网易 ID（不喂 ID） | 5/5，最大差 3.44s |
| `xinghai-wy` | 网易 | 40 | 24 | 24 | 24 | 603ms / 1023ms | 仅 12 首无严格身份网易 ID | 3/3，最大差 3.44s |
| `vkeys-v3-tx` | QQ | 10 | 34 | 31 | 31 | 1336ms / 9433ms | `code=110001`（风控/鉴权）×2、TimeoutError ×1 | 31/31，最大差 4.74s（「后来」295.26s vs 参考 300s，满足 ≤2%） |
| `xunhuisi-qq` | QQ | 20 | 34 | 33 | 33 | 1085ms / 5647ms | `code=403` ×1 | 33/33，最大差 4.67s（同上 ≤2%） |
| `xinghai-kg` | 酷狗 | 40 | 16 | 16 | 16 | 679ms / 885ms | 仅 20 首无严格身份酷狗 ID | 酷狗线未抽入前 2 全曲样本（0），由网易/QQ 线覆盖 |

**合计（直连 320k）**：主 30 首严格身份命中 30/30、流预检通过 30/30、多上游可用 30/30；边界 6 首严格身份命中 6/6、流预检 6/6、多上游 6/6；全曲下载 + ffmpeg 全曲解码主 30 首 60/60、边界 6 首 12/12，最大时长差 4.74s（均在 ≤3s 或 ≤2% 容差内，非 30s 试听）；320k 档被防试听码率拦截 0、假 FLAC 拦截 0。

## 5.1 代理对照组（`http://127.0.0.1:7897`，320k，36 首）

证据：`docs/evidence/k6-25/proxy-30x-320k.json`（出口 IP 前 2 段仍记录为 `117.160.x.x` 为本机出口探测接口返回值，代理链路真实出口受代理服务影响，非大陆家庭宽带/手机网络实测）。

| 后端 | 喂 ID 数 | 解析成功 | 预检通过 | 预检通过延迟 P50 / P95 | 失败明细 |
|---|---|---|---|---|---|
| `gdstudio-wy` | 24 | 0 | 0 | - | TimeoutError ×13、HTTPError ×9、URLError ×2 |
| `bileizhen-wy` | 24 | 21 | 21 | 2677ms / 7439ms | URLError ×3 |
| `xinghai-wy` | 24 | 24 | 24 | 2513ms / 4948ms | 仅无严格身份 ID 12 首 |
| `vkeys-v3-tx` | 34 | 32 | 32 | 2287ms / 4680ms | `code=110001` ×2 |
| `xunhuisi-qq` | 34 | 33 | 33 | 1119ms / 4820ms | `code=403` ×1 |
| `xinghai-kg` | 16 | 16 | 16 | 2846ms / 4210ms | 仅无严格身份 ID 20 首 |

- 代理组主 30 首严格身份 30/30、流预检 30/30；端到端等价阶梯 P50=2009ms、P95=4016ms、Max=7188ms、≤8s 30/30；边界 6 首 P50=2011ms、P95=8015ms、Max=8015ms、≤8s 5/6（「后来 (Live)」8015ms 略超 8s，系代理链路尾延迟叠加 stagger 所致）。
- 代理组全曲解码：主 30 首 59/60（唯一失败为第 30 首「遇见」`vkeys-v3-tx` 下载整曲时 `HTTPError`，属下载阶段网络中断而非音频格式错误，其余 59 条 ffmpeg exit=0 且时长容差通过），边界 6 首 12/12。

## 5.2 `gdstudio` 直连不可达与 `xunhuisi` 延迟现状及调度降权机制

- `gdstudio-wy`（静态 priority 10）在直连 24 次喂 ID 中 0 成功（15 HTTPError + 9 TimeoutError），代理下亦 0 成功（13 TimeoutError + 9 HTTPError + 2 URLError）。虽然静态优先级靠前，但生产 `AggregateBackendScheduler` 的**动态失败冷却**（`failureCooldownThreshold=2`、首次冷却 30s、上限 5min）会在连续失败 2 次后将其暂时移出候选，由同平台健康的 `bileizhen-wy`（静态 priority 30，直连 P50 476ms）与 `xinghai-wy`（priority 40，直连 P50 603ms）及 QQ/酷狗线路立即承接，因此单后端故障不影响整曲起播预算。
- `xunhuisi-qq`（静态 priority 20）直连可用率高（33/34）但延迟方差大（P50 1085ms、P95 5647ms、Max 5839ms），且底层实际为 AAC-LC m4a（约 192k，非 320k MP3）。因此静态优先级低于 `vkeys-v3-tx`（priority 10，320k）和 `gdstudio-wy`（priority 10，320k 声明），高于 `bileizhen-wy`（30）与 `xinghai`（40）；首批并发按平台多样性优先挑 QQ/网易不同上游，避免多个同上游后端互相挤占首波位置。

## 5.3 FLAC 档附加测试与默认 320k 决策实证

证据：`docs/evidence/k6-25/flac-policy-direct.json`（与 `flac-policy-direct` 同内容的 `direct-30x-flac.json`）。

- 请求 FLAC 档时的假 FLAC 拦截（按「后端 × 曲目」次数计）：主 30 首共 **35 次**（`xunhuisi-qq` 28 次、`xinghai-kg` 7 次）；边界 6 首共 **6 次**（`xunhuisi-qq` 5 次、`xinghai-kg` 1 次）；36 首合计 **41 次**（`xunhuisi-qq` 33 次、`xinghai-kg` 8 次）。实证样本中 `xunhuisi-qq` 接口自报 `M4A高品质(320kbps AAC)`，但预检真实首字节容器为 `m4a`（`ftyp`）、估算码率约 193kbps AAC（CDN host `isure6.stream.qqmusic.qq.com`），无 `fLaC` 魔数，被直接判 `fake_flac_rejected=true` 拒绝。
- FLAC 档直连可用性对比：主 30 首流预检通过 29/30（320k 为 30/30），**≥2 独立上游可用从 30/30 骤降到 22/30**；边界 6 首多上游可用从 6/6 降到 **2/6**；`vkeys-v3-tx` 的 `code=110001` 风控拒绝从 2 次增至 11 次（高音质请求更易触发上游风控）。
- 结论：第三方公开接口大量把有损 AAC/MP3 标为「无损」，且真 FLAC 线路集中度高、易触发风控。默认 320k（`High`）优先既保证起播成功率与多上游冗余，又避免假无损误导；用户显式选 `Highest` 时仍保留真实 `fLaC` 魔数校验与假 FLAC 降 320k 保护（仅当预检容器确认为 `flac` 才标无损）。本组 `LOSSLESS_VERIFIED` 如实记为 **NOT_VERIFIED**（未做比特级无损 provenance 证明）。

> 注：`full_track_ffmpeg` 为「全曲下载 + ffmpeg exit=0 + 解码时长与期望差 ≤3s 或 ≤2% + 非 30s 试听」，属 `DECODE_VERIFIED/FULL_TRACK_FFMPEG`，不等同于 `PLAYER_PLAYBACK_VERIFIED` 或 `DEVICE_OUTPUT_VERIFIED`。`FIRST_64KB_PCM` 片段解码未单独作为一档抽样（预检本身仅做 Range 头字节 magic 与长度核验，不冒充 PCM 解码）。

## 6. 端到端首条预检流延迟

Python 生产等价阶梯并发（`staged_race_latency_ms`：firstWave=3 + 2s stagger + restWave，首条通过预检即胜出）：

| 组别 | P50 | P95 | Max | ≤8s | 首曲可播 |
|---|---|---|---|---|---|
| 直连 320k 主 30 首 | 2002ms | 4016ms | 4020ms | 30/30 | 30/30 |
| 直连 320k 边界 6 首 | 1639ms | 2003ms | 2003ms | 6/6 | 6/6 |
| 代理 320k 主 30 首 | 2009ms | 4016ms | 7188ms | 30/30 | 30/30 |
| 代理 320k 边界 6 首 | 2011ms | 8015ms | 8015ms | 5/6 | 6/6 |
| 直连 FLAC 主 30 首 | 2007ms | 4008ms | 4015ms | 30/30 | 29/30 |

### 6.1 生产类本身 JVM runner 实测（优先口径，`STREAM_VERIFIED`）

源码：`provider/runtime/src/desktopTest/kotlin/org/feeluown/mobile/provider/core/aggregate/K625ProductionSchedulerJvmRunner.kt`。直接调用生产 `AggregateBackendScheduler` + `ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS` / `Executor` + `KtorStreamPreflightProbe`（默认 `AggregateSchedulerConfig`：总预算 8s、stagger 2s、预检超时 2.5s、spec 子超时 5s）。运行方式（仓库根目录）：

```bash
./gradlew.bat :provider:runtime:k625ProductionSchedulerRunner \
  -I scripts/k6-25-jvm-runner.init.gradle.kts \
  -PrunnerInput=<输入JSON绝对路径> -PrunnerOutput=<输出JSON绝对路径> [-PrunnerProxy=http://127.0.0.1:7897]
```

输入为 Python 直连组严格身份门禁选出的 30 首平台 ID（`wy`/`tx`/`kg` 分别映射生产 `netease`/`qqmusic`/`kugou` 平台键），每首仅用其严格命中的平台 ID 构造 `AggregateResolveRequest(platformIds = ...)` 走生产池：

| 组别（生产 JVM runner，30 首） | P50 | P95 | Max | ≤8s | 首曲可播（`STREAM_VERIFIED`） |
|---|---|---|---|---|---|
| 直连 320k（`production-scheduler-direct.json`） | 272ms | 5003ms | 5253ms | 28/28（93.3% 占全部 30 首） | 28/30 |
| 代理 320k（`production-scheduler-proxy.json`） | 582ms | 5016ms | 5017ms | 28/28（93.3% 占全部 30 首） | 28/30 |

- 全部 28 首成功歌曲均在 ≤8s 内拿到首条通过预检的流，P50/P95/Max 与 ≥28/30 成功率全部满足第 6 节 P0 门禁 #4。
- 直连未命中的 2 首（#1《晴天》周杰伦、#23《起风了》买辣椒也用券）与代理未命中的 2 首（#4《告白气球》周杰伦、#23《起风了》）均属于**只有 QQ 平台 ID 进入 `platformIds`** 的样本：实测当前匿名网易公开搜索 `api/search/get` 对「晴天」Top10 全部为翻唱/钢琴/乐器版（Top1 为 RyaVocal《晴天 (原唱 周杰伦)》），酷狗匿名搜索「起风了」Top10 也无 325s 原版（仅林俊杰 Live、网友改编版），严格身份门禁因此**拒绝把翻唱 ID 写入 `platformIds`**（包 A 的正确行为）。当 `platformIds` 仅剩 QQ 平台时，池内可用候选只有 `vkeys-v3-tx` 与 `xunhuisi-qq` 两个后端；这些样本竞速时两个 QQ 上游均触到单后端 5s 子超时（`Timeout`），因候选集合已耗尽而在 ~5.0~5.25s 提前结束（未虚报到 8s，也未拿翻唱凑数）。该结果真实揭示了「QQ 单平台依赖 + 双 QQ 上游同时抖动」的残余风险，已列入 K6.26 建议（补充酷我后端直连/解锁匿名网易 ID 来源）。
