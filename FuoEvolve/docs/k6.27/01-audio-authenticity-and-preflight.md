# K6.27 文档 01：原唱录音完整性门禁、串版本诊断与预检窗口（包 A）

## 1. A1 时长覆盖率残曲门禁（修 G01）

K6.26 的 `MIN_ESTIMATED_BPS = 64_000.0` 摊薄下限对短残曲几乎不设防：54.5s 的 320k MP3 约 2.18MB，摊到 215s 期望上算出约 81kbps > 64kbps，预检通过并成为胜者（`gdstudio-wy`《告白气球》ffmpeg 解码仅 54,500ms / 期望 215,000ms，`duration_ratio=0.253`）。

### 1.1 最终公式与单位（内部纯函数 `evaluateDurationCoverage`，`StreamPreflight.kt`）

```
impliedDurationMs = totalBytes.toDouble() * 8.0 / effectiveBitrateKbps
coverage          = impliedDurationMs / expectedDurationMs
```

单位校验：`totalBytes * 8` = bits，`÷ kbps(kbits/s)` = 秒×1000 = 毫秒。
例：`2_180_000 B @ 320kbps = 2_180_000*8/320 = 54_500ms`（54.5s），`54.5/215 = 0.253`。

### 1.2 `effectiveBitrateKbps` 取值与防误杀口径

| 条件 | effectiveBitrateKbps | 说明 |
|---|---|---|
| `isLossless && container == "flac"` | 1_200.0（宽松） | 仅记录 `impliedDurationMs`/`coverage`，**不硬拒、不判 outlier**，避免误杀压缩率差异的真实 FLAC |
| 有损 `quality="320k"` | `minOf(320.0, declaredBitrateKbps)` | 尊重后端诚实低码率声明；`declared` 为 null 或 >320 时取 320 |
| 有损 `quality="192k"` | `minOf(192.0, declaredBitrateKbps)` | 同上 |
| 其他有损（`128k` 等） | `minOf(128.0, declaredBitrateKbps)` | 同上 |

启用条件：`totalBytes != null && totalBytes > 0 && !lengthUnverified && expectedDurationMs != null && expectedDurationMs >= 60_000L`；否则返回空评估（维持 chunked 软胜者现状，不硬拒）。

### 1.3 判定与映射

- `coverage < 0.70` → **硬拒**，`rejectAsPreview=true`，在 `AggregateScheduler.runBackendOnce` 预检 `check.ok` 之后返回 `AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "推算时长约 Xs，低于期望 Ys 的 70%（覆盖率 Z%），疑似残曲/试听片段")`。`PreviewOnly` 在 `updateHealth` 不增加 `consecutiveFailures`、不设 `cooldownUntil`（不冷却整个后端），但计入本次请求该候选失败并写入 attempt.reason（区分「残曲时长不足」与「低码率疑似试听」）。
- `coverage ∈ [0.70, 0.85)` 或 `> 1.20` → `durationOutlier=true`（A2 软降级，不硬拒）。
- `impliedDurationMs`、`durationCoverage` 写入 `AggregateBackendOutcome.Success` 与 `AggregateBackendAttempt.durationCoverage`，供证据输出。

### 1.4 三组真实数字验算（均写入单测断言）

1. `gdstudio` 残曲：2,180,000 B、quality=320k、declared=320、期望 215,000ms → implied=54,500ms、coverage=0.253 < 0.70 → **拒绝（PreviewOnly）**。
2. 诚实 128k 完整曲：3,440,000 B、quality=128k、declared=128、期望 215,000ms → implied=215,000ms、coverage=1.0 → **通过（防误杀）**。
3. VBR 320k 完整曲：7,520,000 B、quality=320k、declared=320、期望 215,000ms → implied=188,000ms、coverage=0.874 ≥ 0.70 → **通过（防误杀）**。

## 2. A2 时长偏离软降级与 `xunhuisi-qq` 串版本诊断

### 2.1 软降级（不硬拒，防误杀不同专辑版时长）

`runStagedRace` 中 `outcome.lengthUnverified || outcome.durationOutlier` 归入 soft winner 层；当同时存在非 outlier 的硬胜者时优先选非 outlier 者，且**不额外阻塞超过原 `totalBudgetMs`**（沿用既有阶梯等待与预算纪律）。

### 2.2 `xunhuisi-qq` 直连低频只读诊断结论

证据：`docs/evidence/k6-27/xunhuisi-diagnose.json`（直连、每首间隔 3s、未落盘音频 URL 与签名 query）。对代码同款请求 `https://api.xunhuisi.store/API/QQMusic/Song.php?mid=<mid>&type=json`：

| 曲目 | QQ mid | HTTP | 响应 title/singer | ffprobe 时长 | 期望时长 | 码率/编码 |
|---|---|---|---|---|---|---|
| 晴天 | 0039MnYb0qxYhV | 200 | 晴天 / 周杰伦 | 269.816s | 269s | 191.8kbps AAC 44.1kHz |
| 后来 | 000XeLXA3X8CTH | 200 | 后来 / 刘若英 | 341.473s | 341s | 190.5kbps AAC 44.1kHz |
| 小幸运 | 001zgoLn3UZwoX | 200 | 小幸运 / 田馥甄 | 263.895s | 263s | 191.5kbps AAC 44.1kHz |
| 漠河舞厅 | 0043nSjv1TtpMv | 200 | 漠河舞厅 / 柳爽 | 334.321s | 334s | 191.8kbps AAC 44.1kHz |

**结论（基于本次真实请求）**：4 个真实 QQ mid 全部返回目标歌名、目标歌手，ffprobe 时长与期望误差均 <0.5%，约 191kbps AAC 完整曲目，**未发现接口按内部缓存映射错配或串歌**。因此 K6.26 `decode-and-identity.json` 中 `xunhuisi-qq`《后来》与 `gdstudio-wy`/`xinghai-kg` 的 0.701 低相关，属**《后来》存在约 300s 与约 341s 两个发行版本的版本差异**（本次实测 xunhuisi 的《后来》为 341.47s，与 `xinghai-kg` 解码 338.14s 同为 5:40 档完整版），不是串歌。按 A2 口径：**不降权 `xunhuisi-qq`，保持 priority=20**，通过时长覆盖率软优先减少偏离版本被选中的概率；版本差异与残余低相关在包 D 复测中进一步核实。

## 3. `StreamPreflight` 重定向修复（G10 / A3-7）

`KtorStreamPreflightProbe` 重定向分支中 `AggregateUrlPolicy.resolveRedirectLocation(currentUrl, location) ?: currentUrl` 改为：解析失败（空串、`javascript:`、`ftp:` 等非法 scheme）直接返回 `StreamPreflightResult(ok=false, failureCategory=RedirectInvalid)`，不再回退为自身 URL 原地空转重试耗预检预算。

## 4. 包 A 测试证据（`K627PreflightDurationGateTest`，93 套件用例中本文件 8 项）

`A3_1_54_5秒残曲拦截为PreviewOnly且不冷却后端`、`A3_2_30秒320k片段对240秒期望拦截为PreviewOnly`、`A3_3_诚实128k完整曲215秒不被误杀成为胜者`、`A3_4_VBR320k完整曲不误杀且存在非outlier硬胜者时优先选非outlier`、`A3_5_lengthUnverified不做时长硬拒但仅作soft winner`、`A3_6_declaredBitrate128即使请求320k档也按128推算不误杀`、`A3_7_重定向Location非法直接返回RedirectInvalid不原地空转`，另含 `纯函数单位校验_2_18MB在320k推算54_5秒` 与既有 `AggregateSchedulerTest` / `StreamPreflightProbeTest` 全部回归通过。
