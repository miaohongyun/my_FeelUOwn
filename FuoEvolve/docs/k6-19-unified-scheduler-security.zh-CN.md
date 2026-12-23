# K6.19 任务 D：统一聚合源调度与网络安全

> 基线：`work/android-community-discovery` HEAD `5100a44d276368a12e2533c38161d88d1303ccf6`（K6.18 已推送），K6.18 报告与证据保持不变。
> 本文描述星澜与全豆要两个适配器**共同依赖**的底座能力，代码位于 `provider/runtime/src/commonMain/kotlin/org/feeluown/mobile/provider/core/aggregate/`，回归测试位于 `provider/runtime/src/desktopTest/kotlin/org/feeluown/mobile/provider/core/aggregate/AggregateSchedulerTest.kt`。

## 1. 结论摘要

- D1 统一后端模型、D2 调度规则、D3 网络安全**全部落地为可运行代码**，并通过 `provider/runtime:desktopTest` 的 `AggregateUrlPolicyTest` 与 `AggregateSchedulerTest` 覆盖。
- 两个适配器**不各自复制一套调度器**：`StellarWaveProvider` 与 `QuandouyaProvider` 分别持有各自的后端台账与工厂，共用 `AggregateBackendScheduler`、`AggregatePlatformSearch`、`AggregateUrlPolicy`。
- 关键产品边界不变：新 Provider 只注册不默认启用；回退只发生在用户已显式开启的 Provider **内部后端层**，不会自动启用用户关闭的来源；搜索与播放解析分开评价；运行时质量证据最多到 `Declared`/`MetadataVerified`，不因 `flac`/`hires`/`master` 字符串宣称无损。

## 2. D1 统一后端模型

`AggregateModels.kt` 中的 `AggregateBackendSpec` 完整覆盖任务要求字段（名称按项目风格调整）：

| 任务要求 | 实际字段 | 说明 |
| --- | --- | --- |
| `sourceId` | `sourceId` | `stellarwave-aggregate` / `quandouya-aggregate`，保证故障可独立定位 |
| `backendId` | `backendId` | 如 `gdstudio-wy`、`vkeys-v3-tx`、`qdy-gdstudio-wy` |
| `platform` | `platform: AggregatePlatform` | `Netease`/`QQMusic`/`Kuwo`/`Kugou`/`Migu` 等 |
| `capabilities` | `capabilities: Set<AggregateCapability>` | `Search`/`ResolveUrl`/`Metadata`/`Lyrics` 等，搜索与解析分离 |
| `priority` | `priority: Int` | 排序键，越小越优先 |
| `timeout` | `timeout: Duration` | 单后端超时（默认 8s） |
| `qualitySupport` | `qualitySupport: Set<String>` | 声明支持的码率/档位，仅作声明 |
| `credentialRequirement` | `credentialRequirement: AggregateCredentialRequirement` | 无/用户凭据/服务端凭据/卡密；含凭据后端一律隔离 |
| `licenseStatus` | `licenseStatus: AggregateLicenseStatus` | 第三方公开接口条款未核实，默认保守 |
| `healthStatus` | `AggregateBackendHealth.status` | `Healthy`/`Degraded`/`CoolingDown`/`Unavailable`/`Unknown` |
| `lastSuccessAt` | `AggregateBackendHealth.lastSuccessAt` | 毫秒时间戳 |
| `lastFailureReason` | `AggregateBackendHealth.lastFailureReason` | 分类失败原因字符串 |
| 底层去重键 | `upstreamKey` | 指向真实 API/运营方，`gdstudio-api-php` 与 `vkeys-api` 各唯一 |

配套模型：`AggregateQualityDeclaration`、`AggregateBackendAttempt`、`AggregateResolvedAudio`、`AggregateResolutionFailure`、`AggregateResolutionResult`、`AggregateBackendOutcome`、`AggregateResolveRequest`、`AggregateSongHit`、`AggregateSchedulerConfig`。

`AggregateQualityEvidenceLevel` 对应任务 E4 的五级证据：`Declared(1)`、`MetadataVerified(2)`、`StreamVerified(3)`、`DecodeVerified(4)`、`LosslessVerified(5)`；**运行时调度器只会产出前两级**，第 3–5 级必须靠真实流获取与解码证据，不能由字符串推断。

## 3. D2 调度规则（代码 + 测试对应）

| 规则 | 实现位置 | 回归用例 |
| --- | --- | --- |
| 并发数有上限，避免请求风暴 | `AggregateBackendScheduler.candidates()` + `raceFirstSuccess()`，前 `maxConcurrent`（默认 3）并发竞速，其余顺序回退 | `有界并发不超限且首个成功即胜出` |
| 单后端超时不无限阻塞 | `withTimeoutOrNull(spec.timeout)` 包裹每次后端调用，超时记 `Timeout` 并进入健康统计 | `单后端超时后顺序回退到可用后端` |
| 同歌曲同后端并发请求合并 | `inFlightMutex` 保护 `in-flight key = source|backend|platform|songId|quality`，follower 标记 `coalesced=true` | `同歌曲同后端并发请求合并为一次上游调用` |
| 连续失败进入短暂冷却，之后允许重新探测 | `failureCooldownThreshold=2`，`cooldownBaseMillis=30s` 指数退避至 `cooldownMaxMillis=5min`，到期转 `Degraded` 允许探测 | `连续失败进入冷却且到期后重新探测` |
| 回退保留用户关闭来源的设置 | `candidates()` 仅从已注册、已启用且 `allowedBackendIds` 允许的后端中筛选；`ProviderComposition` 层决定哪些 Provider 进入路由，新源默认不在 `DEFAULT_ENABLED_PROVIDER_IDS` | `allowedBackendIds 不自动启用未允许后端` + `K619AggregateProviderRegistrationTest` |
| 高音质优先有可靠证据后端，不满足时清晰说明 | `qualitySupport` 过滤候选；`assessQuality()` 仅在 `size*8/duration` 与声明码率误差 ≤10% 时升 `MetadataVerified`，否则保持 `Declared`；**永不因 `flac`/`hires` 字符串升级为 `LosslessVerified`** | `质量降级明确标注且声明无损不升级为真实无损证据` |
| 搜索与播放解析分开评价 | `AggregatePlatformSearch` 独立负责四平台搜索，返回 `AggregateSongHit`；`AggregateBackendScheduler` 只负责 `ResolveUrl`，两者无隐含成功推导 | `StellarWaveProviderTest` / `QuandouyaProviderTest` 中搜索与解析分别断言 |

补充指标：`AggregateBackendAttempt` 保留 `sourceId`/`backendId`/`upstreamKey`/`qualityDeclaration`/`failureKind`/`elapsedMs`，`AggregateResolutionResult` 汇总全部尝试轨迹；单后端失效只影响该后端健康状态，不判定整个聚合源不可用，也不因单个后端成功宣布整个聚合源可用。

## 4. D3 网络安全（未放宽任何现有策略）

`AggregateUrlPolicy` 与现有 `LxNetworkPolicy` / `InternetArchiveUrlSecurity` 等价或更严格；**未修改 `network_security_config.xml`**，未关闭 TLS 证书校验，未信任用户 CA，未新增放宽域名。

1. **API 入口校验** `apiRejectionReason(rawUrl, allowedHosts)`：仅 HTTPS、非空 host 白名单；拒绝 userinfo、非标准端口、IP 字面量、localhost、IPv6 字面量、私网/回环/链路本地/保留 IPv4。
2. **音频 URL 校验与升级** `validateOrUpgradeAudioUrl(rawUrl)`：仅允许已审核 CDN 白名单（`m701/m801/m802/p1/p2.music.126.net`、`ws.stream.qqmusic.qq.com`、`isure.stream.qqmusic.qq.com`）的明文 HTTP 升级为 HTTPS，并再次执行 host 白名单与危险目标检查；其余明文 HTTP 一律拒绝。
3. **规范化绕过防护** `dangerousTargetReason()`：归一化十进制/八进制/十六进制 IPv4（`127.1`、`0x7f000001`、`2130706433`、`0177.0.0.1` 等），阻止 SSRF 绕过写法。
4. **敏感信息脱敏** `redact(raw)`：仅保留 `scheme://host[:port]/path`，移除 query/fragment/userinfo，路径截断 120 字符。播放 URL 的签名 query（`vkey` 等）只用于实际播放请求，禁止进入日志、报告或证据文件。
5. **资源上限**：复用 `readProviderBodyBounded()` 512KiB 响应上限，`maxJsonDepth=32`、`maxRedirects=3`、`timeout=8s`；与 `ProviderHttpClient` 的连接/请求超时和缓存策略一致，不自建无上限 HTTP 客户端。

对应回归用例：`AggregateUrlPolicyTest`（白名单 HTTPS、私网/回环/IP 变体拒绝、明文音频 CDN 升级与脱敏、后端返回不安全地址被策略拒绝）。

## 5. 与 K6.18 安全结论的关系

- K6.18 中 `network_security_config.xml` 的 `cleartextTrafficPermitted=true`（局域网/投屏保留）仍为已知问题，本阶段**未收窄、未放宽**，需真机与局域网环境验收后再处理。
- K6.18 的 `SensitiveUrlLog` 8 处脱敏、`LxNetworkPolicy` SSRF 防护保持原样；新增 `AggregateUrlPolicy` 作为聚合源适配器专用前置校验，不修改全局策略。
- 本阶段所有真实流验证只在本机临时目录完成，证据文件仅落盘脱敏后的主机、编码、时长、码率与解码结果，不含真实播放 URL query 或任何凭据。
