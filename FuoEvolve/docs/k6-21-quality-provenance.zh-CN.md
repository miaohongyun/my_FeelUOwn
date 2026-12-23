# K6.21-H 真实音质与无损证据专项（含 H3 无损增强与预取代码事实核查）

- 日期：2026-12-23；分支 `work/android-community-discovery`；基线 HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）。
- 方法：只读代码与测试审计；结构化证据 `docs/evidence/k6-21/lossless-enhance-audit.json`。
- **一句话结论（H3）：无损增强不阻塞基本播放——原音源先解析，找不到无损最多等待 `losslessPlaybackWaitSeconds`（默认 10 秒，可配 0–30 秒）后回退原音源；但移动网络下「播放期增强」不受 `losslessPrefetchWifiOnly` 约束，仍会产生额外检索/下载流量，且首次播放可能增加最长 10 秒等待；未实现播放中实时切档重解析。**

## H1 音质展示与保守声明

- 统一档位由 `core/model/.../QualityEvidence.kt:37-71` `classifyQualityTier()` 计算：`LOSSLESS_VERIFIED` 必须同时满足无损编码/容器 + 非声明式验证方法（CONTAINER_HEADER/DECODER_REPORT/SPECTRAL_ANALYSIS/FINGERPRINT）+ 已知母带/授权来源 `masterProvenance` + 无已知有损转码链；否则只记 `LOSSLESS_FORMAT_ONLY`。默认 `QualityEvidence()` 为 `UNKNOWN`。`CatalogPresentation.kt:183-189` 映射 UI 文案：「无损（已核验）/无损格式/高码率/标准音质/音质未知」，不凭扩展名或码率宣传无损。
- `shared/.../SearchFeatureBindings.kt:99-135` 对 `stellarwave-aggregate`、`quandouya-aggregate`、`publicweb-aggregate` 均显式 `canProvideHighQuality = false`、`canProvideLicenseInfo = false`、`canDownload = false`、`healthStatus = UNKNOWN`，与 K6.20「质量仅声明级」一致；`UnifiedCatalogSearchAdapter.kt:187` 默认 `qualityResolver = { QualityEvidence() }`（即「音质未知」）。
- **需记录的展示旁路**：H3 无损增强返回的 `PlaybackPayload.audioQuality` 形如「FLAC 候选 · 完整校验中」或「FLAC · 频谱启发式检查通过 · 24bit/48000Hz · 本地缓存」（`LosslessEnhancer.kt:114,341-345`），由 `RuntimeFullPlayer.kt:451-456` 以 `InfoTag` 直接展示，绕过 `CatalogPresentationMapper.qualityLabel`。该文案描述的是 FLAC 容器/频谱启发式筛查结果，未宣称「母带已核验」，不构成 K6.20 意义上的 `LOSSLESS_VERIFIED` 虚假声明，但属于「音质等级证据链之外的播放态标签」，应在验收中如实区分。

## H2 无损 5 级证据（沿用 K6.20，不夸大）

沿用 `docs/k6-20-quality-evidence.zh-CN.md` 与 `docs/evidence/k6-20/quality-evidence.json` 结论，**本次未重跑网络探测、未新增无损样本**：

- 批量 809 条成功线路全部 `STREAM_VERIFIED`；完整 784、疑似试听/片段 25；批量 `DECODE_VERIFIED = 0`、`LOSSLESS_VERIFIED = 0`。
- xunhuisi 上游「320kbps AAC」实测约 192k AAC-LC（应用已改保守声明 192k）；xinghai 酷狗 42/145（29%）声明 320k 未兑现（约 128k 或 <2MB 片段）；bileizhen 16bit/44.1kHz FLAC 仅 `DECODE_VERIFIED`（频谱与同曲 320k mp3 接近，无法排除有损转码）。
- vkeys `quality=10`（平凡之路，24bit/48kHz FLAC，63,971,339 字节）单样本达 `LOSSLESS_VERIFIED`，但同曲 `quality=9` 风控、整体 53.6% 风控、不可稳定复现 → **产品上无稳定可用的无损来源**。
- 代码侧 `QualityEvidence.kt:37-60` 的 `LOSSLESS_VERIFIED` 判定同样不把「FLAC 扩展名/容器」当母带证明；与 H2 一致。

## H3 无损增强与预取：实际消费代码事实核查

### 3.1 设置项默认值与消费点

`shared/.../AppSettingsContracts.kt:98-104`：
`losslessEnhanceEnabled = true`、`losslessPrefetchEnabled = true`、`losslessPrefetchWifiOnly = true`、`losslessPlaybackWaitSeconds = 10`。
设置页 `SettingsFeatureScreen.kt:737-780` 通过 `SettingsFeatureController.kt:220-232` 更新；`AppSettingsRepository.kt:263-266,366-370` 持久化与恢复。

| 设置项 | 实际消费代码 | 事实 |
|---|---|---|
| `losslessEnhanceEnabled` | `LosslessEnhancer.isEnabled()` (`:78`)、`isPrefetchEnabled()` (`:80`)、`enhanceForPlayback()` (`:95`)、`findValidatedEntry()` (`:122`)、`LosslessPlaybackProvider.resolve()` (`:55`)、`LosslessDownloadQualityResolver` (`:94`) | 关闭后 `LosslessPlaybackProvider` 直接返回原音源，不启动增强/预取/下载替换 |
| `losslessPrefetchEnabled` | `LosslessEnhancer.isPrefetchEnabled()` (`:80`)、`prefetch()` (`:136`) | 仅影响下一首预取，不影响当前播放的 `enhanceForPlayback()` |
| `losslessPrefetchWifiOnly` | **仅** `LosslessEnhancer.prefetch()` (`:137`) | **仅拦截预取**；播放期 `enhanceForPlayback()` 未检查此开关 |
| `losslessPlaybackWaitSeconds` | `LosslessEnhancer.playbackWaitMillis()` (`:82-83`，`coerceIn(0,30)`)、`enhanceForPlayback()` (`:103` `withTimeoutOrNull`) | 默认 10 秒，超时返回 `null` → 回退原音源 |

### 3.2 无损来源与资源消耗

- 来源顺序 `LosslessEnhancer.kt:52`：`SubsonicClient`（需用户自建 `subsonicEnabled`）→ `JamendoClient`（需 `jamendoClientId`）→ `InternetArchiveClient`；`runSession()` `:160-231` 逐源 `search()` → `probeFlacHeader()`（Range 0-65535，5s 连接超时/12s 读超时，`FlacHttpTransport.kt:29-63,119-120`）→ 达到 `session.playable` 后 `downloadAndValidate()`（全文件下载 + `FlacValidator.validate()` 容器/频谱启发式校验，单文件上限 220MB `LosslessModels.kt:50`，缓存总上限 1.5GB 并按最旧淘汰 `LosslessCacheStore.kt:44-61`）。
- 退避机制：来源失败 3 分钟退避（`SOURCE_BACKOFF_MS`）、单曲失败 10 分钟退避（`TRACK_RETRY_BACKOFF_MS`）、内存 `sessions[key]` 去重（`:151-158,239-282`）；`prefetch()` 在 `AndroidAppContainer.kt:345-357` 由播放状态 `(currentTrackId, queue)` 变化时对下一首触发。
- 播放链路接线：`AndroidAppContainer.kt:128-130` `playbackProvider = LosslessPlaybackProvider(delegate = basePlaybackProvider, enhancer = losslessEnhancer)`；`:159-163` `AndroidDownloadRepository` 使用该 provider 解析下载；`:319-322` 下载选质经 `LosslessDownloadQualityResolver`（仅 `AudioQualityPolicy.Highest` 且无已校验缓存时最多等 35 秒，超时回落原解析，`:77-106`）。

### 3.3 逐问代码事实结论

| H3 问题 | 结论 | 代码依据 |
|---|---|---|
| 无损来源缺失时普通播放是否被阻塞？ | **不被阻塞，但有条件延迟**：`LosslessPlaybackProvider.resolve()` `:40-48` 先 `delegate.resolve()` 原音源；原音源成功且非无损/已开启增强时进入 `enhanceForPlayback()`，最多等待 `losslessPlaybackWaitSeconds`（默认 10s）后返回 `null` 并使用原音源；原音源失败且找不到无损时抛出原始异常，保留既有跳过/智能替换逻辑 | `LosslessPlaybackProvider.kt:31-68`、`LosslessEnhancer.kt:94-118` |
| 失败后是否及时回退？ | **是（有时延上限）**：超时或 `playable` 完成为 `null` 立刻返回原音源；来源 3 分钟/单曲 10 分钟退避避免每首卡超时；下载侧 `LosslessDownloadQualityResolver` 35 秒超时回退 | `LosslessEnhancer.kt:103-107,215-229,239-282`、`LosslessPlaybackProvider.kt:94-106` |
| 移动网络是否产生额外流量？ | **是（存在明显缝隙）**：`losslessPrefetchWifiOnly=true` 只拦截 `prefetch()`；`enhanceForPlayback()` 无蜂窝判定，在移动网络下首播未缓存曲目仍会向 3 个来源检索、探测 FLAC 头，并在 `runSession()` 中后台下载完整 FLAC 校验（单文件 ≤220MB）并写入缓存；开启增强时属代码事实上的额外移动流量 | `LosslessEnhancer.kt:94-118,135-149,160-231`、`AndroidAppContainer.kt:111,140-145` |
| 预取是否消耗过多资源？ | **有上限但体积可观**：单曲 ≤220MB、缓存 ≤1.5GB 且 LRU 淘汰、仅对队列下一首、Wi-Fi 门禁 + 单曲/来源退避 + session 去重；后台单协程池 `Dispatchers.IO`。风险是长队列连播且命中开放曲库时累计下载量可达缓存上限 1.5GB；预取下载不受播放超时 10s 限制（`runSession` 在 `scope` 独立运行） | `LosslessModels.kt:47-50`、`LosslessCacheStore.kt:44-61`、`LosslessEnhancer.kt:54,135-149`、`AndroidAppContainer.kt:345-357` |
| 音质切换是否保持播放进度？ | **未实现播放中无缝切档**：`wifiAudioQualityPolicy`/`cellularAudioQualityPolicy` 只影响下一次 `KotlinProviderRepository.resolveTrack()` (`:172-179`)；`SettingsFeature.kt:208-224` 更新策略时不重启/不重解析当前播放，故**当前曲目进度不丢但音质也不即时切换**；`LosslessEnhanceEnabled` 变更同理需下次解析生效 | `KotlinProviderRepository.kt:172-179,279-281`、`SettingsFeature.kt:208-224`、`SettingsFeatureController.kt:220-232` |
| 是否因追求无损影响基本听歌体验？ | **可能，但可配置缓解**：首次播放每首未缓存且未退避的曲目，在最坏情况下增加最多 10 秒等待（默认；可设 0 秒关闭等待）；移动网络下该等待同样存在且伴随额外流量。缓存命中、已是 FLAC/本地文件、关闭增强或退避期内均无等待。默认 `true` 对「网络受限 + 无自建/开放 FLAC 命中」的家庭用户有可感知首播延迟风险 | `AppSettingsContracts.kt:98-104`、`LosslessEnhancer.kt:86-118`、`FlacHttpTransport.kt:118-121` |

### 3.4 测试与真机边界

- 无损模块 JVM 单测：`FlacValidatorTest`、`LosslessCandidateMatchingTest`、`LosslessLocationDetectionTest`、`SensitiveUrlLogTest`（仅解析、匹配、URL 脱敏等纯逻辑）；`LosslessEnhancer` / `LosslessPlaybackProvider` / `LosslessCacheStore` / `FlacHttpTransport` **无网络与播放端到端测试**。
- 真机播放等待时延、移动网络流量、缓存淘汰、切档行为均 **NOT_RUN**；H2 无损证据全盘沿用 K6.20，不把增强器找到的 FLAC 候选升级为 `LOSSLESS_VERIFIED`。
