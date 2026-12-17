# K6.5 长青替代 Provider 整改（Jamendo → Audius）

> 阶段：K6.5 / B
> 工作分支：`work/android-community-discovery`
> 基线：`8dead1fb3ffa698ad15f5557e7df6695c06e6dba`（K6.4 完成点）
> 日期：2026-12-17
> 性质：真实工程整改 + 真实公开 API 验证；**不是长青历史脚本移植**，也不宣称覆盖历史商业曲库。

## 1. K6.4 的问题

K6.4 交付的 `ChangqingIndependentProvider` 虽然完成了生产注册，但存在三个问题，K6.5 明确纠正：

| 问题 | K6.4 状态 | K6.5 整改 |
|---|---|---|
| 曲库重复 | `ChangqingOpenCatalogApi` 调用 Jamendo API v3.0，与既有 `jamendo` Provider 曲库完全重复 | 改用 Audius 公开 API v1，与 `jamendo` 不再共享任何接口或曲库 |
| 冒名风险 | `ChangqingIndependentProviderFactory(dynamic.jamendoClientId)` 复用 Jamendo `client_id`，容易被理解为“长青就是 Jamendo” | 不再依赖 Jamendo 凭据；名称明确为“长青替代 · Audius 开放曲库” |
| 未默认启用 | K6.4 仅注册、不默认启用 | 通过真实搜索 / URL 重取 / 音频响应 / 本机解码后，进入 `DEFAULT_ENABLED_PROVIDER_IDS`、`DEFAULT_PROVIDER_ORDER_IDS` 与 `PROVIDER_DEFAULTS_ADDED_IN_V2` |

同时明确验收级别是分开的，不能互相替代：

- 生产注册 ≠ 默认启用；
- 默认启用 ≠ 真实搜索成功；
- 真实搜索成功 ≠ 真实解析成功；
- 真实解析成功 ≠ 音频 HTTP 200/206；
- 音频 206 ≠ App 播放器解码播放；
- 本机 ffmpeg 解码 ≠ Android 真机 / 中国大陆网络播放验收。

## 2. 整改内容

### 2.1 接口与模型

| 文件 | K6.4 | K6.5 |
|---|---|---|
| `ChangqingOpenCatalogModels.kt` | Jamendo 曲目模型 | `ChangqingCatalogTrack`（Audius 字段：id、title、artist、durationSeconds、artworkUrl、shareUrl、isStreamable、streamUrl、license）与 `ChangqingCatalogFailure` |
| `ChangqingOpenCatalogApi.kt` | Jamendo `/tracks/` + client_id | Audius API v1 独立客户端，无任何凭据 |
| `ChangqingIndependentProvider.kt` | Jamendo 映射与解析 | Audius 映射、详情重取、保守许可 |
| `ChangqingIndependentProviderTest.kt` | Jamendo 夹具 | 6 个 Audius 夹具测试 |
| `ChangqingIndependentProviderRealApiTest.kt` | Jamendo 真实验证 | Audius 真实验证 + ffmpeg 解码 2 秒 |

### 2.2 Audius 接口细节

基础地址：`https://api.audius.co/v1`，只使用公开的 `app_name=feeluown` 标识，不涉及账号、会员、付费或任何内嵌凭据。

- 搜索：`GET /tracks/search?query={keyword}&app_name=feeluown&limit={1..50}`
  - 空关键词直接返回空结果，不发请求；
  - 解析 `data[]`，只保留 `is_streamable` 与 `is_available` 都为 true 的曲目；
  - 艺术家取 `user.name`；封面取 `artwork["480x480"]`，退回 `150x150`；
  - 分享页由 `permalink` 拼成 `https://audius.co...`；
  - 流地址为 `{baseUrl}/tracks/{id}/stream?app_name=feeluown`，每次由 id 重新生成，不复用旧链接。
- 详情重取：`GET /tracks/{id}?app_name=feeluown`
  - 解析后校验返回 `id` 与请求 `id` 一致；
  - 不存在、不可播或请求失败返回 `null`，调用方不得伪造地址。
- 错误分类：
  - 网络异常 / 超时 → `ProviderFailureKind.Network`；
  - 非 2xx、响应超限（有界读取）、JSON 契约不符 → `ProviderFailureKind.UpstreamContractChanged`；
  - `CancellationException` 原样上抛，不吞取消；
  - 正常无匹配返回空列表且不携带 failure。
- 超时与读取：`withTimeoutOrNull(8_000)` 在 `Dispatchers.Default` 上计时，响应体走 `readProviderBodyBounded` 有界读取。

### 2.3 播放前重取与有限重试

`resolve()` 不直接使用搜索结果里的流地址，而是：

1. 从 `track.providerId` / `track.id` 取出 Audius track id；
2. 最多 3 次调用 `trackById`（间隔 300ms）；
3. 只有 `isStreamable == true` 且流地址非空才返回 `PlaybackPayload`；
4. 否则返回 `null`，由上层走正常的失败/回退流程。

原因：Audius 的 `/stream` 会经 302/307 跳转到带时效签名的 CDN，搜索结果里的地址不能当长期地址复用。

### 2.4 保守许可

Audius 曲目由平台用户上传，接口不提供逐曲授权文件，`license` 字段通常为 null。因此：

```kotlin
TrackLicense(
    licenseType = "UNKNOWN",
    licenseUrl = null,
    playLicense = isStreamable,
    downloadLicense = false,
    commercialUseAllowed = false,
    derivativesAllowed = false,
    redistributionAllowed = false,
    licenseSource = "audius-api:is_streamable",
    personalCopyAllowed = false,
    platformDownloadAllowed = false,
    downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN,
    downloadPermissionReason = "Audius 曲目许可未逐曲声明，下载权限未核实",
)
```

曲目标签：`changqing-independent`、`audius`、`open-catalog`、`coverage:open-catalog-alternative`、`rights:unknown-platform`。

### 2.5 生产注册与默认启用

```kotlin
// shared/.../ProviderComposition.kt
private fun factories(dynamic: DynamicProviderDependencies): List<KotlinProviderFactory> =
    staticFactories +
        LxScriptProviderFactory(dynamic.scriptSource) +
        JamendoProviderFactory(dynamic.jamendoClientId) +
        // K6.5：长青替代改用 Audius 公开 API，不再复用 Jamendo client_id / 曲库。
        ChangqingIndependentProviderFactory() +
        ...
```

```kotlin
// shared/.../AppSettingsContracts.kt
val DEFAULT_ENABLED_PROVIDER_IDS = setOf(
    "netease", "qqmusic", "bilibili", "modeb", "jamendo",
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)
val DEFAULT_PROVIDER_ORDER_IDS = listOf(
    "netease", "qqmusic", "bilibili", "lxscript", "ytmusic", "modeb", "jamendo",
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)
val PROVIDER_DEFAULTS_ADDED_IN_V2 = setOf(
    "changqing-independent", "stellarwave-independent", "yuanli-independent",
)
```

`ChangqingIndependentProviderFactory` 不再接收 `jamendoClientId`，只接收可选 `appName`（默认 `feeluown`），由生产组合注入共享 HTTP 客户端。

## 3. 真实验证结果

### 3.1 opt-in 测试（`FUOE_REAL_VERIFY=1`，`Proxy.NO_PROXY` 直连）

```text
[REAL][changqing] search id=937qObw name=Open Wide artist=... source=audius
[REAL][changqing] resolve id=937qObw host=api.audius.co
[REAL][changqing] audio HTTP=206 type=audio/mpeg bytes=bytes=16
[REAL][changqing] ffmpeg decoded 2s ok
```

### 3.2 验收脚本（`bash scripts/k6-5-acceptance.sh desktop`，2026-12-17 11:40:46）

```text
== 1/4 Audius（changqing-independent）==
[PASS] audius 搜索: HTTP=200 type=application/json bytes=36072 remote=127.0.0.1
audius track id=937qObw
[PASS] audius 详情重取: HTTP=200 type=application/json bytes=7352 remote=127.0.0.1
[PASS] audius 音频 Range: HTTP=206 type=audio/mpeg bytes=16 remote=127.0.0.1
[PASS] audius ffmpeg 解码 2s 成功（仅本机解码，不等于 App/真机播放）
```

证据边界（必须如实理解）：

- `remote=127.0.0.1` 说明当前主机即使不显式传代理参数，出口仍被本机代理 / TUN 接管；**只能算当前主机环境成功，不能写成中国大陆家庭宽带或移动数据直连成功**；
- ffmpeg 解码 2 秒只证明拿到的是可解码音频流，不等于 App 播放器播放、后台播放、切歌或网络切换恢复；
- 未在 Android 模拟器或真机验证。

### 3.3 Mock 测试（`provider/changqing` commonTest，6 个）

| 用例 | 验证点 |
|---|---|
| `searchMapsAudiusFieldsAndKeepsConservativeLicense` | 字段映射、过滤不可播、`licenseType=UNKNOWN`、下载权限保守 |
| `emptyKeywordNeverCallsNetwork` | 空关键词不发请求、返回空结果 |
| `httpAndNetworkFailuresAreNotReportedAsEmptySearch` | 500 与网络异常不被当作“没搜到” |
| `resolveRefreshesStreamUrlInsteadOfReusingSearchLink` | 播放前重取详情并生成新地址 |
| `nonStreamableDetailReturnsNullInsteadOfFakeUrl` | 详情不可播返回 null，不伪造 URL |
| `factoryUsesInjectedNetworkAndIndependentIdentity` | Factory 身份与注入依赖 |

### 3.4 注册与默认启用测试（`shared` commonTest）

`ChangqingIndependentProviderRegistrationTest`：

- `registeredInProviderComposition`：展示名含“长青替代”和“Audius”；
- `defaultEnabledAfterK65Acceptance`：在 `DEFAULT_ENABLED_PROVIDER_IDS`、`DEFAULT_PROVIDER_ORDER_IDS`、`PROVIDER_DEFAULTS_ADDED_IN_V2` 中；
- `factoryCreatesProviderWithIndependentIdentity`：Factory 创建成功、身份正确、不声明未实现能力。

## 4. 仍然没有做到的事

- **不覆盖长青历史商业曲库**：Audius 是开放曲库替代，曲目覆盖、中文歌曲覆盖与长青历史脚本宣称的资源不是同一回事，UI 与报告都必须称为“长青替代 · Audius 开放曲库”；
- **许可未逐曲核实**：Audius 曲目许可多为空，统一保守标 `UNKNOWN`，不开放下载；
- **未完成 App 播放器与真机播放验收**：当前只有本机 HTTP + ffmpeg 解码证据；
- **未完成中国大陆家庭 Wi-Fi / 移动数据验收**；
- **未复用任何长青历史脚本**：历史脚本仍是 `STATIC_BLOCKED`，未进入信任目录或运行时。

## 5. 安全结论

- 未读取、执行、复制、反混淆长青历史 JS；
- 未复用会员绕过、SVIP、混淆或卡密逻辑；
- 未硬编码任何凭据，也不依赖 Jamendo `client_id`；
- 未把 Jamendo 曲库复制成长青曲库；
- 未放宽安装策略、Gateway、SSRF 或域名白名单；
- 未伪造搜索结果、播放地址、许可或验证结论。

## 6. 提交记录

- 代码与主体文档提交：`294835b08f022d1c1ca4dea66238c55f77456a42`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
