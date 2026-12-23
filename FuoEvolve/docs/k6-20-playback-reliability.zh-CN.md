# K6.20-E 播放可靠性与回退能力

- 日期：2026-12-23
- 范围：统一播放路由（E1）、失败分类（E2）、稳定性实测（E3）、成功定义（E4）。
- 依据：`provider/runtime` 聚合调度器（`AggregateScheduler`、`AggregateModels`）、`provider/publicweb`（`PublicWebBackends`、`PublicWebProvider`）、200 条实测证据 `docs/evidence/k6-20/coverage-cases.json`、`coverage-summary.json`、`failed-samples.json`，以及 `AggregateSchedulerTest` / `PublicWebProviderTest`。

## 1. 统一播放路由（E1）

### 1.1 调度规则（`AggregateScheduler`）

1. **候选筛选**：仅 `disposition == Enabled` 的后端进入候选；平台匹配；`qualitySupport` 非空并按 `selectQuality` 选择不高于请求档位的实际声明档位；过滤请求 `disabledBackendIds`、调度器 `userDisabledBackendIds` 与健康状态 `Disabled` 的后端。
2. **独立上游去重**：候选按 `priority` 排序后 `distinctBy { spec.upstreamKey }` —— **同一底层 API 在单次解析中最多尝试一次**（星澜 `gdstudio-wy`、全豆要 `qdy-gdstudio-wy`、公开网络 `gdstudio` 共享 `gdstudio-api-php`，不会重复请求；星海 `wy`/`kg` 共享 `xinghai-kxwa`，同一首歌也只保留优先级更高的一个候选）。
3. **有界并发与回退**：取前 `maxConcurrent = 3` 个候选并发竞速，第一个成功即返回（`raceFirstSuccess`），其余协程取消；若前 3 个全部失败，继续按顺序尝试后续候选（回退到其他独立上游）；每个后端单次请求超时 8s；同一请求键（`source|backend|platform|songId|quality`）有 in-flight 合并，避免重复打上游。
4. **不把试听当完整**：后端返回试听（`PreviewOnly`）时该候选记为失败并继续尝试其他上游，不把试听片段作为完整替代；高音质失败时只记录实际声明档位，`assessQuality` 在「请求 320k、后端仅声明 192k/128k」时明确写「按实际声明记录，未伪造高音质」。
5. **不匹配版本不替代原曲**：版本/身份约束在搜索层（严格身份匹配）完成，解析只接受严格命中候选的歌曲 ID；`AggregateResolveRequest` 携带 `title/artist/durationMs` 用于元数据自洽校验。
6. **用户来源开关优先**：`setUserDisabledBackends(ids)` 将对应后端置为 `Disabled`、清空冷却并记录在 `userDisabledBackendIds`；此后 `candidates()` 与 `probeBackend()` 都不再触碰该后端，`updateHealth()` 也不会把它改回 `Healthy`。用户显式关闭的来源不会被健康探测或回退重新启用。

### 1.2 健康状态机（A3 落地）

`AggregateHealthStatus` 7 态：`Healthy`、`Degraded`、`RateLimited`、`CoolingDown`、`Unavailable`、`Disabled`、`Unknown`。

| 事件 | 状态迁移 |
|---|---|
| 首次使用 | `Unknown`（不因一次成功标长期健康；成功仅置 `Healthy` 并记录 `lastSuccessAtMillis`） |
| 单次偶发失败 | `Degraded`，累计 `failureCount`；未达阈值不冷却、不永久禁用 |
| 连续失败 ≥ `failureCooldownThreshold`（默认 2） | `CoolingDown`，`cooldownUntil = now + 30s × 2^(n-1)`，上限 5 分钟（指数退避） |
| 限流（HTTP 429 / 业务限流码） | 立即 `RateLimited`，记录 `lastRetryAfterMillis`；`cooldownUntil = now + max(backoff, retryAfter)`，上限取 `max(5min, retryAfter)`，尊重上游 `Retry-After` |
| 冷却到期 | 允许一次 half-open 低频探测（`probeBackend`，标记 `halfOpenProbed`）；成功恢复 `Healthy`，失败重新冷却 |
| 冷却期内 | `probeBackend` 与 `candidates()` 均不触发上游请求 |
| 用户关闭 | `Disabled`；不参与调度；健康探测返回 null；不因任何结果恢复 |
| `resetHealth()` | 清空健康状态与 `userDisabledBackendIds`（仅测试/显式重置使用） |

`AggregateBackendHealth` 保留 `failureCount`、`successCount`、`lastFailureKind`、`lastSuccessAtMillis`、`lastFailureAtMillis`、`lastRetryAfterMillis`、`halfOpenProbed`，便于诊断界面区分失败原因与最近成功时间。

## 2. 失败分类（E2）

`AggregatePlaybackFailure` 11 类，与后端技术分类 `AggregateFailureKind` 分离，并提供普通用户文案（不暴露 API/域名/状态码）：

| 分类 | 用户文案 | 触发示例（本次实测） |
|---|---|---|
| `SONG_NOT_FOUND` | 没有找到这首歌的可用版本 | xunhuisi code≠200 5 次；bileizhen 404 1 次；xinghai code 非 200 2 次 |
| `SOURCE_UNAVAILABLE` | 暂时没有可用播放来源 | gdstudio 521/5xx 1 次；vkeys code 110000 17 次 |
| `RATE_LIMITED` | 当前来源繁忙，请稍后再试 | gdstudio HTTP 429 37 次（`retryAfterMillis` 透传） |
| `AUTH_REQUIRED` | 该歌曲需要登录对应平台后才能播放 | vkeys `code=110001` 127 次；xinghai 403（`该音源仅对认证用户开放`） |
| `LICENSE_RESTRICTED` | 该歌曲暂未获得播放授权 | `RejectedByPolicy`（未审计/被拒后端） |
| `PREVIEW_ONLY` | 当前只有试听片段，不是完整歌曲 | xunhuisi 128kbps / 试听 URL；E1-085 实测片段 |
| `INVALID_AUDIO_URL` | 暂时没有可用播放来源 | 302 Location 非白名单/非 HTTPS 可升级主机（本次 57 次均为探测脚本白名单未含 m7/m8） |
| `STREAM_FAILED` | 播放失败，请稍后重试 | 流读取失败（由播放层上报） |
| `DECODE_FAILED` | 当前设备无法播放该音频格式 | 解码失败（由播放层上报） |
| `QUALITY_UNVERIFIED` | 无法确认该音质可用，已按普通音质处理 | `UnsupportedQuality`（请求档位不支持） |
| `NETWORK_TIMEOUT` | 网络超时，请稍后重试 | `AggregateFailureKind.Timeout`（8s 超时） |

映射函数 `AggregateFailureKind.toPlaybackFailure()` 覆盖全部 13 个后端失败类型；`AggregateResolutionFailure.playbackFailure` 供上层路由与界面统一使用。单元测试 `K6_20 十一类播放失败分类映射完整且用户文案不暴露技术细节` 守护。

## 3. 稳定性实测（E3）

### 3.1 测试方式与频率约束

- 200 条查询按固定顺序逐曲解析；每个上游单次请求间隔：gdstudio 1500ms、vkeys 800ms、xunhuisi 600ms、bileizhen 700ms、xinghai 500ms；单曲单上游最多 2 个严格命中候选，命中即换下一上游；遇到 429 立即停止该上游本曲其余候选。
- 不并发压测、不重试风暴、不轮换 IP/代理、不规避风控；`vkeys quality=10` 仅 1 次低频单样本（见质量报告），未批量调用高音质档。

### 3.2 逐上游实测（200 条批量，共 1057 次解析尝试）

| upstreamKey | 平台 | 尝试 | 成功 | 成功率 | 失败分布 |
|---|---|---|---|---|---|
| `xunhuisi-store` | tx | 178 | 173 | 97.2% | SONG_NOT_FOUND 5 |
| `xinghai-kxwa` | kg | 146 | 145 | 99.3% | SONG_NOT_FOUND 1 |
| `xinghai-kxwa` | wy | 166 | 144 | 86.7% | INVALID_AUDIO_URL 21、SONG_NOT_FOUND 1 |
| `bileizhen-top` | wy | 166 | 144 | 86.7% | INVALID_AUDIO_URL 21、SONG_NOT_FOUND 1 |
| `gdstudio-api-php` | wy | 164 | 111 | 67.7% | **RATE_LIMITED 37**、INVALID_AUDIO_URL 15、SOURCE_UNAVAILABLE 1 |
| `vkeys-api` | tx | 237 | 93 | 39.2% | **AUTH_REQUIRED 127**、SOURCE_UNAVAILABLE 17 |

要点：
1. **gdstudio**：164 次中 37 次 429（22.6%），与 K6.19 批量 0 成功、单曲低频可用的结论一致；所有 37 首触发 429 的歌曲均通过其他上游完整可播（37/37）。
2. **vkeys**：237 次中 127 次 `110001` 风控（53.6%），比 K6.19（118 次中 34 次）明显上升，且 17 次 `110000` 失败；82 首遇到 vkeys 风控的歌曲中 81 首仍通过其他上游完整可播（仅 E1-085 为试听片段）。**vkeys 不能承担主力，仅限低频使用。**
3. **xunhuisi / xinghai / bileizhen**：接口成功率高（97.2% / 99.3%（kg）、86.7%（wy）/ 86.7%）；其失败中 `INVALID_AUDIO_URL` 均为 m7/m8 主机被探测脚本白名单误拒（见覆盖报告第 4 节），非上游不可用；真实失败只有少量 `SONG_NOT_FOUND`。
4. **xinghai 酷狗线路**：解析成功率 99.3%，但质量报告显示 29% 的线路实际只有约 128k 或片段（声明 320k 未兑现）；属「可用但质量声明不可靠」。
5. **超时/断流**：本批 1057 次尝试中无 `NETWORK_TIMEOUT`；未做人工中途断流注入测试（不伪造结果，列为未执行项）。

### 3.3 真实回退效果

- 200 首中 **109 首**出现过至少一次上游失败尝试，其中 **107 首（98.2%）最终完整可播**（未播的 2 首为 E1-085 试听片段与 E2-024 三上游均失败）。
- 37 首遇到 gdstudio 429 的歌曲 **37/37 可播**；82 首遇到 vkeys 风控的歌曲 **81/82 可播**。
- 200 首完整可播歌曲的线路数分布：1 条 6 首、2 条 17 首、3 条 35 首、4 条 60 首、5 条 58 首 → **≥2 条独立线路 170 首（85.0%）**、**≥3 条 153 首（76.5%）**。
- 自动化层面：`AggregateSchedulerTest` 覆盖并发竞速首个成功、失败回退、同一 upstreamKey 只尝试一次、限流冷却、half-open 探测、用户关闭不复活；`PublicWebProviderTest` 覆盖 302 升级、非白名单拒绝、试听隔离、403 归类 AUTH_REQUIRED、同 upstreamKey 只尝试一次、用户关闭来源不探测。

## 4. 成功定义（E4）与本次口径

| 条件 | 批量 200 条执行情况 |
|---|---|
| 歌曲身份正确 | 严格身份匹配（歌名+歌手+版本/时长约束），未命中不解析 |
| 非试听 | 声明码率 <256kbps 或总大小 <2MB 判 `previewSuspect`，不计入完整播放（E1-085 被排除） |
| 音频数据实际获取 | Range `bytes=0-1023` 真实字节，HTTP 206/200、字节数 ≥512、非 HTML（809 条成功线路全部通过） |
| 格式可识别 | Content-Type 为音频类型且前 4 字节为 ID3/MP4/FLAC 等真实魔数；`application/octet-stream` 但 ID3 魔数的 15 条按音频接受 |
| 完整文件或足够完整流可解码 | **批量只到 STREAM_VERIFIED**（未逐条全流下载解码）；完整解码 `DECODE_VERIFIED` 仅对固定对照曲样本执行（K6.19 4 个样本 + K6.20 xunhuisi 3 个样本 + bileizhen lossless + vkeys q10），不把 STREAM_VERIFIED 冒充解码通过 |
| 记录实际上游与音质证据 | 每条线路记录 `upstreamKey`、平台、`audioHost`（仅主机）、声明档位、总大小、证据级别；无真实 URL/query/vkey |

## 5. 结论与局限

1. 统一路由、独立上游去重、11 类失败分类、7 态健康机、限流冷却与 half-open、用户关闭不复活均已实现并有自动化测试覆盖。
2. 真实回退有效：200 首中 170 首有 ≥2 条独立完整线路，107/109 首出现上游失败的歌曲最终可播。
3. 原有两个上游稳定性**没有改善**：gdstudio 仍 22.6% 429、vkeys 风控升至 53.6%；改善来自新增上游与多线路回退，而不是原上游变稳。
4. 局限：未做中途断流注入、未做长时间连续播放稳定性测试、未在 Android 真机/中国大陆网络验证；vkeys/gdstudio 风控比例会随环境与请求量波动。
