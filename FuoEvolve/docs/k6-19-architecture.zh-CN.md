# K6.19 任务 A：现有接入架构盘点与两个适配器的模块边界

> 基线：`work/android-community-discovery` HEAD `5100a44d276368a12e2533c38161d88d1303ccf6`（K6.18 已推送），工作区起始 clean，master `fc05530c…` 未动。
> 本文只描述**实际存在**的 FuoEvolve 架构与本专项新增边界；不把上游脚本的运行时当成产品能力，也不把文档登记当成接入完成。

## 1. 结论摘要

- FuoEvolve 已有完整的「统一曲库模型 → Provider 搜索 → 合并 → 播放路由 → 质量证据 → 下载许可门禁」链路，本专项**不重复实现**统一曲库或播放器。
- 星澜（StellarWave）与全豆要（Quandouya）各自建立**独立 KMP 模块** `provider/stellarwave`、`provider/quandouya`，各自持有后端清单/来源链与工厂，复用同一套底层调度器与网络安全策略；不合成一个无法定位故障的「大聚合源」。
- 两个新 Provider ID 为 `stellarwave-aggregate`、`quandouya-aggregate`，与历史 `stellarwave-independent`（ccMixter）、`qdy-opengameart`（OpenGameArt）**完全区分**；均**不进入** `DEFAULT_ENABLED_PROVIDER_IDS` / `DEFAULT_PROVIDER_ORDER_IDS`，默认关闭，用户显式开启后才进入搜索与播放路由。

## 2. 现有接入架构（已核验源码）

| 层 | 关键文件/类型 | 实际职责 | 对新适配器的约束 |
| --- | --- | --- | --- |
| 统一曲库模型 | `core/model/.../CatalogModels.kt`、`MediaModels.kt`、`QualityEvidence.kt` | `MusicTrack`、`CanonicalTrack`、`SourceTrackRef`、`CatalogSearchMerger`、`StableCatalogIdentity`、`SongVersionMatch`；`QualityEvidence` 与 `classifyQualityTier()` 严格区分声明与验证 | 新适配器只产出 `MusicTrack`，身份用 `platform:songId` 稳定编码；版本/同名判断不靠歌名字符串 |
| 能力注册表 | `core/model/.../SourceCapabilityRegistry.kt` | 未注册来源保守默认 `canResolvePlayback=false`；注册只改变进程内能力视图，不改用户启用状态 | 新适配器保守注册：`canProvideHighQuality=false`、`canProvideLicenseInfo=false`、`canDownload=false`、`healthStatus=UNKNOWN` |
| Provider 契约 | `provider/api/.../ProviderContracts.kt`、`ProviderFailureContracts.kt`、`RepositoryContracts.kt` | `KotlinMusicProvider` SPI（`search`/`resolve`/`availableQualities`/认证等）、`ProviderSearchResults`、`ProviderFailure(Kind)`、`BaseKotlinProvider` | 新适配器实现 `search` 与 `resolve`，失败返回 `null` 并保留 `ProviderFailure` 分类；不伪造能力 |
| 搜索合并 | `shared/.../feature/provider/KotlinProviderRepository.kt` | `searchAll()` 并发调用启用 Provider（`supervisorScope` + `async` + `awaitAll`）、`distinctBy` 合并；`resolveTrack()` 按 wifi/cellular 策略选质量 | 新适配器不修改合并逻辑；单源失败不影响其他源 |
| 播放路由 | `playback/api/.../PlaybackContracts.kt`、`AudioQualityProfile.kt` | `PlaybackPayload` 含 `url`/`headers`/`qualityProfile`/`source`/`providerName`；`AudioQualityEvidence` 区分 ProviderDeclared/AccountVerified/ContainerVerified/SpectralVerified/PlaybackEngine | `resolve()` 只回填**声明级**质量，运行时不得把 `flac`/`hires` 写成 `LOSSLESS_VERIFIED` |
| 统一网络层 | `provider/runtime/.../network/ProviderNetwork.kt`、`BoundedBody.kt` | `ProviderHttpClient`（SafeRead 重试、8MB 缓存、连接 10s/请求 30s）、`readProviderBodyBounded()` 512KiB 上限；`createSharedProviderHttpClient()` | 新适配器复用同一网络配置与有界读取；不自建无超时/无上限的 HTTP 客户端 |
| URL 安全 | `provider/lxruntime/.../LxNetworkPolicy.kt`、`provider/community/.../InternetArchiveUrlSecurity.kt` | SSRF 拒绝 localhost/IPv6 字面量/私网/回环/保留 IPv4（含非标准写法）；受控 GET 逐跳校验重定向；`SensitiveUrlLog` 脱敏 | 新适配器在 `provider/runtime/aggregate/AggregateUrlPolicy.kt` 实现**等价或更严格**策略：HTTPS-only、非空白名单、IP 字面量拒绝、userinfo/非标准端口拒绝、明文音频 URL 仅对已审核 CDN 做 https 升级 |
| 用户设置/优先级/回退 | `shared/.../core/model/AppSettingsContracts.kt`、`ProviderComposition.kt` | `DEFAULT_ENABLED_PROVIDER_IDS`（19 默认）、`DEFAULT_PROVIDER_ORDER_IDS`（21 顺序）、`migrateProviderDefaults`；`staticFactories` 顺序即优先级 | 新适配器只注册不默认启用；不写迁移、不回补、不抢占顺序；回退只发生在 Provider 内部后端层 |
| LX 运行时 | `provider/lxruntime`（`LxScriptProvider`、`LxSongSearchRegistry`、平台搜索器） | LX 协议只有 `musicUrl` 无搜索；搜索由 kw/kg 等公开接口补齐 | 新适配器**不执行、不嵌入**历史 LX 脚本；只复用同样的公开平台搜索端点思路，独立实现 |
| MusicFree | `provider/musicfree`（Audiomack 单一试点） | 社区来源注册但不默认启用 | 与 K6.19 新适配器同级：注册、默认关闭、显式开启 |
| 下载许可门禁 | `core/model`（`TrackLicense`/`evaluateDownloadPermission`/`DownloadPermissionStatus`） | 默认拒绝未知许可，不因为可播放就允许下载 | 新适配器不声明 `canDownload`、`canProvideLicenseInfo`；不绕过下载门禁 |

## 3. 接入架构图

```text
使用者（搜索框 / 播放路由）
        │
        ▼
┌──────────────────────────────┐
│ UI / feature:search          │  统一曲库模型 + CatalogSearchMerger
│ KotlinProviderRepository     │  并发搜索启用 Provider、按策略解析
└──────────────┬───────────────┘
               │ KotlinMusicProvider SPI（search / resolve / availableQualities）
   ┌───────────┼────────────┬────────────────────────┐
   ▼           ▼            ▼                        ▼
既有原生     LX Runtime   StellarWaveProvider       QuandouyaProvider
(netease/    (历史脚本，   (stellarwave-aggregate)   (quandouya-aggregate)
 qqmusic/     默认不启用)   ┌──────────────────┐      ┌──────────────────┐
 bilibili…)                │ StellarWave      │      │ QuandouyaSource  │
                           │ Backends 台账    │      │ Chain 台账       │
                           └────────┬─────────┘      └────────┬─────────┘
                                    │                         │
                           ┌────────▼─────────────────────────▼────────┐
                           │ provider/runtime/aggregate（共用底座）      │
                           │ · AggregateBackendSpec/Health（D1 全字段） │
                           │ · AggregateBackendScheduler（D2 调度）      │
                           │ · AggregateUrlPolicy（D3 安全）             │
                           │ · AggregatePlatformSearch（E2 搜索）        │
                           │ · AggregateQualityEvidenceLevel（E4 分级） │
                           └────────┬────────────────────────────────────┘
                                    │ ProviderHttpClient + BoundedBody + 安全策略
                                    ▼
                        已审计 HTTPS 后端（gdstudio / vkeys）
                        高风险后端全部隔离，不进入调度候选
```

## 4. 两个适配器的模块边界、接口契约、生产依赖与测试入口

| 项 | 星澜 StellarWave | 全豆要 Quandouya |
| --- | --- | --- |
| 模块 | `provider/stellarwave` (`provider:stellarwave`) | `provider/quandouya` (`provider:quandouya`) |
| Provider ID | `stellarwave-aggregate` | `quandouya-aggregate` |
| 后端台账 | `StellarWaveBackends.AUDITED_BACKENDS`（星澜脚本全部后端 + 处置） | `QuandouyaSourceChain.AUDITED_BACKENDS`（`SOURCE_HANDLERS` 全部 handler + 处置） |
| 合规接入 | `gdstudio-wy`（wy 320k FLAC）、`vkeys-v3-tx`（tx 320k） | `qdy-gdstudio-wy`（wy 320k FLAC，与星澜同源去重） |
| 隔离清单 | 内嵌凭据/明文 HTTP/不可达/试听/官方重复，共 20+ 项 | qsvip/changqingVip/nianxinVip/suyinQQ/suyin163/… 共 11 项 |
| 搜索 | `AggregatePlatformSearch`（wy/tx/kw/kg 公开搜索，mg 返回 HTML 明确排除） | 同左（独立实例，故障互不影响） |
| 解析 | `AggregateBackendScheduler` + 自身 `Executor` | 同左（自身 `Executor` 独立实现，可单独定位故障） |
| 契约 | `KotlinMusicProvider`：`search` / `resolve` / `resolveDetailed`（诊断） | 同左 |
| 生产依赖 | `implementation(project(":provider:runtime"))` + coroutines/serialization/ktor-client-core | 同左 |
| 注册点 | `settings.gradle.kts`、`shared/build.gradle.kts`、`ProviderComposition.factories()`、`createProductionSourceCapabilityRegistry()` | 同左 |
| 测试入口 | `provider/stellarwave/src/commonTest`（MockEngine）、`src/desktopTest`（真实网络 opt-in） | `provider/quandouya/src/commonTest`（MockEngine）、`src/desktopTest`（真实网络 opt-in） |
| 默认启用 | 否（`DEFAULT_ENABLED_PROVIDER_IDS` 未改） | 否 |

## 5. 安全与合规边界（不因接入而放宽）

1. 不执行上游历史脚本、不移植混淆运行时、不复制任何内嵌卡密/Cookie/Token/API Key/魔数。
2. 不放宽 `network_security_config.xml` 的 cleartext 设置；新适配器出站一律 HTTPS，明文音频 URL 仅在审核 CDN 白名单内升级。
3. 不绕过会员/VIP/SVIP/付费/试听限制；`qsvip`、长青/念心 SVIP、QQ 官方试听、oiapi 30 秒片段全部隔离。
4. 不把 HTTP 200/206、播放器 READY 或返回一个 URL 当真实播放成功；E 任务用 Range + ffprobe/ffmpeg 解码证据分级。
5. 回退不自动启用用户关闭的来源；`allowedBackendIds` 过滤与生活周期内的启用状态完全由上层控制。
6. 日志只输出脱敏 URL（`AggregateUrlPolicy.redact()`），播放 URL 的 vkey/签名不进入日志或报告。

## 6. 与 K6.18 的关系

K6.18 的 10 份报告、`docs/evidence/k6-18/` 与 manifest 保持不变；本专项不改其结论，也不把 K6.18 的 BLOCKED 真机项改写成通过。K6.19 的验证限于自动化测试、Mock 网络、桌面真实公开接口探测与桌面播放/解码验证，不声称 Android 真机出声验收。
