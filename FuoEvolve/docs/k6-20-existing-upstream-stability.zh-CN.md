# K6.20-A 现有播放上游稳定性复核（gdstudio / vkeys）

- 日期：2026-12-23
- 基线：`work/android-community-discovery` @ `69fd691f996c3a7ed6de705f300729595d657760`
- 范围：K6.19 已接入的两个播放上游 `gdstudio-api-php`（星澜 `gdstudio-wy`、全豆要 `qdy-gdstudio-wy`）与 `vkeys-api`（星澜 `vkeys-v3-tx`），以及 K6.20 统一健康状态改造。
- 探测方式：桌面真实网络，低频顺序单请求（gdstudio 间隔 ≥12s，vkeys 间隔 ≥12s），不并发、不重试风暴、不切换代理/IP、不轮换 IP；仅读取公开接口响应与标准 Range 1KB。探测原始记录见 `docs/evidence/k6-20/upstream-probe-a.json`、`upstream-probe-vkeys-q10.json`（已脱敏，不含真实播放 URL query）。
- 约束：本节所有结论均来自低频实测与 K6.19 的批量实测对照；不通过高频重试、代理切换或 IP 轮换规避限流。

## 1. A1 gdstudio 专项（`music-api.gdstudio.xyz`）

### 1.1 探测结果（低频单请求）

| 探测 | 请求 | HTTP | 耗时 | 关键响应 |
|---|---|---|---|---|
| 单曲 wy 320 | `types=url&source=netease&id=28815250&br=320` | 200 | 1071ms | `server: cloudflare`、`cf-cache-status: DYNAMIC`、`cache-control: no-cache, no-store`；返回 `url/br/size/from`，`br=320`、`size=12087507` |
| 12s 后另一曲 wy 320 | `id=518904120` | 200 | 921ms | 返回 `url`，`br=320`、`size=12042493` |
| 12s 后另一曲 wy 320 | `id=186016` | 200 | 965ms | 接口 200 但 `url` 为空、`br=0`、`size=0`（版权/地区受限曲目，接口不返回错误码） |
| 平台范围 tencent | `source=tencent` | 400 | 830ms | `Value of 'source' is not supported.` |
| 平台范围 kuwo | `source=kuwo` | 400 | 419ms | 同上 |
| 平台范围 kugou | `source=kugou` | 400 | 440ms | 同上 |

### 1.2 与 K6.19 批量结果的对照

- K6.19 实测（112 条固定查询、顺序单线程、间隔 1.5s、最多 2 个候选/曲）：`gdstudio-api-php` 批量 **0 成功**，失败为 **HTTP 521 × 53 + HTTP 429 × 50**。
- 本次 K6.20 低频（≥12s 间隔）单曲请求：**HTTP 200 且返回完整曲目 url 成功**（`size` 与时长自洽，可 Range 校验），仅 1 首版权受限曲目返回 200 空 url。
- 响应头 `server: cloudflare`、`cf-cache-status: DYNAMIC`、无 `cf-mitigated`、429 响应未提供 `Retry-After`。

### 1.3 结论（四选一）

**结论：仅限低频使用（并建议在批量/连续场景下暂时熔断）。**

- 521 与 429 均发生在 **Cloudflare 边缘/CDN 层**（`server: cloudflare`，521 为源站不可达/Cloudflare 拒绝，429 为边缘限流），不是业务层「无版权」错误；K6.19 的批量 0 成功是**连续批量调用触发 Cloudflare 限流/防护**，不是单曲永久不可用。
- 单曲低频可用，但没有任何 `Retry-After` 可尊重，连续调用会再次触发 521/429；因此：
  - 不允许并发批量解析，不允许自动重试风暴；
  - 建议保留为**低频、单曲、用户主动播放时的后备来源**，并在调度器中以较长冷却（≥60s 起步）与 429 冷却对待；
  - 在需要批量解析的场景（如搜索预取、批量校验）应视为不可用。
- 星澜 `gdstudio-wy` 与全豆要 `qdy-gdstudio-wy` 指向**同一底层 API 与同一 `upstreamKey=gdstudio-api-php`**：两个适配器不能视为两个独立来源；统一调度与实测中均按同一上游去重，只尝试一次。
- 公开使用条件：接口为第三方公开无签名接口，**未找到明确公开使用条款/授权声明**；许可状态仍为 `ThirdPartyPublicUnverified`，不进入默认启用集。

## 2. A2 vkeys 专项（`api.vkeys.cn`）

### 2.1 探测结果（低频单请求）

| 探测 | 请求 | HTTP | 结果 |
|---|---|---|---|
| quality=8 第 1 曲 | `music/tencent/song/link?mid=000T1Ws32MWrUj&quality=8` | 200 | `code 0`、`kbps 319kbps`，返回完整曲目 |
| 12s 后 quality=8 第 2 曲 | `mid=004cbLh83jDnHr` | 200 | `code 110001`「cookie异常：账号被风控无法获取」 |
| 12s 后 quality=8 第 3 曲 | `mid=003hjhJP0C1Gxh` | 200 | `code 110001` 同上 |
| quality=9 | 同一曲 | 200 | `code 110001` 风控 |
| quality=10（高音质档） | 同一曲 | 200 | `code 0`、`1696kbps`，返回 `ws.stream.qqmusic.qq.com/*.flac` |

quality=10 单次成功样本的技术证据（`upstream-probe-vkeys-q10.json`）：

- Range `bytes=0-1023` → HTTP 206，`Content-Range: bytes 0-1023/63971339`，`content-type: audio/x-ogg`；
- 完整下载 63,971,339 字节；`ffprobe`：`codec_name=flac`、`sample_rate=48000`、`channels=2`、`bits_per_raw_sample=24`、`duration=301.000000`、`bit_rate=1700234`；
- `ffmpeg` 全流解码 `rc=0`；
- 高频能量（highpass 16k/18k/20k/21k/22k/23k volumedetect mean −44.5/−48.4/−53.5/−56.9/−61.6/−69.7 dB，max −12.1/−15.4/−19.8/−23.4/−28.2/−37.8 dB）对比同曲 320k mp3（22kHz 处 mean −91.0 dB）与 16bit/44.1kHz FLAC（22kHz 处 −91.0 dB）在 **22kHz 以上仍有明显真实能量**（超过 CD 奈奎斯特 22.05kHz），结合 FLAC 24bit/48kHz 容器与全流解码 rc=0，该单样本达到 `LOSSLESS_VERIFIED`（详见 `k6-20-quality-evidence.zh-CN.md`）；但 quality=9 同曲仍返回 `110001` 风控、quality=10 仅单次低频成功、不可稳定复现 → 高音质档位不能作为产品稳定来源。

### 2.2 风控类型与分布

- 风控拒绝为 **业务层 JSON 错误**（HTTP 200 + `code=110001`，message「cookie异常：账号被风控无法获取」），**不是 HTTP 429**，响应无 `Retry-After`。
- K6.19 112 条批量实测：`vkeys-api` **34 条风控**（`code=110001`），其余成功返回 320k mp3 完整曲目。
- 本次低频：quality=8 第 1 首成功、间隔 12s 后第 2/3 首即风控；quality=9 风控、quality=10 单次成功。说明风控**随机/账号池轮换**，与单次请求频率无严格线性关系，但随请求量增加失败率上升。
- 平台/音质：仅 QQ 音乐（`tencent`）可用；`quality=8`（320k mp3）为主力；`quality=9/10`（高音质/无损）不稳定，K6.19 与本次多次触发 110001。

### 2.3 结论（四选一）

**结论：仅限低频使用。**

- `quality=8` 320k mp3 完整曲目可用，但业务层风控随机且无 Retry-After；按 `AuthRequired`/`RateLimited` 语义处理：进入冷却（建议 ≥60s）并降低尝试频率，不绕过风控、不盗用/轮换第三方 cookie 凭据。
- `quality=9/10` 高音质档位不可作为稳定来源；`quality=10` 单次成功仅作为**单样本技术证据**（24bit/48kHz FLAC，达到 `LOSSLESS_VERIFIED` 单样本级别，见质量报告），因不可稳定复现，不进入常规播放与产品级无损声明。
- 公开条款：`api.vkeys.cn` 为第三方公开接口，未找到明确公开使用条款/授权；许可状态 `ThirdPartyPublicUnverified`，不默认启用。
- 无官方替代接口可确认。

## 3. A3 统一健康状态改造（已实现）

K6.20 在 `provider/runtime` 统一聚合层实现（`AggregateModels.kt` / `AggregateScheduler.kt`）：

| 要求 | 实现 |
|---|---|
| 状态枚举 | `AggregateHealthStatus`：`Healthy` / `Degraded` / `RateLimited` / `CoolingDown` / `Unavailable` / `Disabled` / `Unknown` |
| 不因一次偶发失败永久禁用 | 非限流失败按阈值进入 `Degraded`，连续失败达到阈值才 `CoolingDown`；冷却到期允许重新尝试 |
| 不因一次成功标长期健康 | 每次失败都会更新 `lastFailureKind/lastFailureAt/consecutiveFailures`；成功仅表示最近一次成功，`successCount/failureCount` 与 `lastSuccessAt` 可观测 |
| 429 尊重限流信息 | `AggregateBackendOutcome.Failure.retryAfterMillis` 进入调度器；`RateLimited` 立即置 `AggregateHealthStatus.RateLimited`，`cooldownUntil = now + max(backoff, Retry-After)`，并记录 `lastRetryAfterMillis`；冷却至少覆盖 Retry-After（超过上限时以 Retry-After 为准） |
| 连续失败冷却 | 指数退避 `cooldownBaseMillis(30s) → cooldownMaxMillis(5min)` |
| 冷却后低频健康探测 | 新增 `probeBackend(backendId, request)`：仅当后端非 `Healthy`、非 `Disabled`、冷却已到期时执行一次探测；冷却期内直接返回 null 不发请求；探测结果写回健康状态（half-open） |
| 用户关闭来源后不允许健康探测重新启用 | 新增 `setUserDisabledBackends(ids)` 与 `AggregateResolveRequest.disabledBackendIds`：用户关闭后状态置 `Disabled` 并清空冷却；`candidates()`、`probeBackend()` 均跳过；执行结果回调 `updateHealth` 也不会把 `Disabled` 改回 `Healthy`；用户重新开启后恢复为 `Unknown`，需重新验证 |
| 保留失败分类与最近成功时间 | `AggregateBackendHealth` 保留 `lastFailureKind`、`lastFailureReason`、`lastSuccessAt`、`lastFailureAt`、`lastRetryAfterMillis`、`halfOpenProbed`；新增 11 类面向用户的 `AggregatePlaybackFailure` 映射（`toPlaybackFailure()` / `userMessage()`） |
| 同底层 API 不重复尝试 | 调度器 `candidates()` 按 `upstreamKey` 去重，一次解析中同一上游只尝试一次 |

回归测试（`provider/runtime/.../AggregateSchedulerTest.kt`）覆盖：

- `K6_20 限流立即进入 RATE_LIMITED 并尊重 Retry-After`
- `K6_20 冷却到期前健康探测不触发上游且到期后可 half-open 恢复`
- `K6_20 用户关闭的后端不参与调度且健康探测不会重新启用`
- `K6_20 同一底层上游在一次解析中只尝试一次`
- `K6_20 十一类播放失败分类映射完整且用户文案不暴露技术细节`

## 4. 结论摘要

| 上游 | 底层身份 | 本次结论 | 默认启用 | 备注 |
|---|---|---|---|---|
| `gdstudio-api-php` | `music-api.gdstudio.xyz`（Cloudflare 前置） | **仅限低频使用**（批量场景应暂时熔断） | 否 | 星澜/全豆要共享同一 upstreamKey |
| `vkeys-api` | `api.vkeys.cn` | **仅限低频使用** | 否 | quality=8 随机风控；quality=9/10 不稳定，不可作常规高音质来源 |

两个 K6.19 上游的稳定性问题在 K6.20 **没有根除**：gdstudio 受 Cloudflare 限流约束只能低频，vkeys 受业务层账号风控约束随机失败。因此 K6.20 必须新增真正独立的播放上游（见 `k6-20-independent-upstream-inventory.zh-CN.md` 与 `k6-20-playback-reliability.zh-CN.md`）。
