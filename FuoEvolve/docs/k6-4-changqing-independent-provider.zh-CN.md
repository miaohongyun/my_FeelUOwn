# K6.4 长青独立 Provider 实现与验证

> 阶段：K6.4 / P0
> 工作分支：`work/android-community-discovery`
> 性质：真实工程实现 + 真实公开 API 验证；**不是审计报告，也不是长青历史脚本移植**。
> 默认启用：否。通过真实网络链路验证不等于取得默认启用资格。

## 1. 交付结论

本阶段新增独立模块 `provider/changqing`，实现 `ChangqingIndependentProvider`（Provider ID：`changqing-independent`），并在 `ProviderComposition` 中完成生产注册。

它做到：

- 搜索开放曲库曲目；
- 按 ID 重新取曲目详情与播放地址；
- 把播放地址映射为统一 `PlaybackPayload`；
- 把曲目映射为统一 `MusicTrack`，保留 CC 许可、许可链接和“开放曲库替代”标签；
- 对缺凭据、网络错误、上游契约变化做分类失败；
- 通过 Mock 与 opt-in 真实公开 API 测试。

它**没有做到**，也不得宣称做到：

- 复现长青历史商业曲库；
- 复用长青历史 JS 的会员绕过、SVIP、混淆逻辑或卡密；
- 执行、反混淆或复制任何历史脚本字节；
- 取得中国大陆家庭宽带 / 移动网络 / Android 真机播放证据；
- 取得默认启用资格。

## 2. 为什么不移植长青历史脚本

K6.3 已确认长青本地字节存在会员绕过与混淆，且没有可核对的原作者发布链、脚本级 LICENSE 或 SHA 授权闭环。把脚本翻译成 Kotlin 不会消除这些来源与授权问题，只会把同一风险换一种语言承载。

因此 K6.4 选择“**合法公开接口独立 Provider**”：

- 只调用 Jamendo API v3.0 `/tracks/` 公开接口；
- client_id 由运行时注入，不硬编码凭据；
- 结果明确标注 `open-catalog` 与 `coverage:open-catalog-alternative`；
- UI / 报告必须称为“长青替代 · 开放曲库”，不得冒充原曲库或同等资源覆盖。

## 3. 代码结构

| 文件 | 职责 |
|---|---|
| `provider/changqing/build.gradle.kts` | 新模块构建定义，依赖 runtime、coroutines、serialization、ktor |
| `ChangqingOpenCatalogModels.kt` | 开放曲库模型、失败原因、保守 CC 许可解析 |
| `ChangqingOpenCatalogApi.kt` | Jamendo API v3.0 独立客户端，不含历史脚本逻辑 |
| `ChangqingIndependentProvider.kt` | 统一 Provider 实现、Factory、播放 URL 重取 |
| `ChangqingIndependentProviderTest.kt` | MockEngine 单元测试 |
| `ChangqingIndependentProviderRealApiTest.kt` | opt-in 真实验证，默认不执行 |
| `ChangqingIndependentProviderRegistrationTest.kt` | 生产注册与默认启用门禁测试 |

生产注册点：

```kotlin
// shared/src/commonMain/kotlin/org/feeluown/mobile/ProviderComposition.kt
private fun factories(dynamic: DynamicProviderDependencies): List<KotlinProviderFactory> =
    staticFactories +
        LxScriptProviderFactory(dynamic.scriptSource) +
        JamendoProviderFactory(dynamic.jamendoClientId) +
        ChangqingIndependentProviderFactory(dynamic.jamendoClientId)
```

`shared/build.gradle.kts` 增加 `implementation(project(":provider:changqing"))`，否则生产组合点无法编译。

## 4. 搜索与播放链路

### 4.1 搜索

```kotlin
override suspend fun search(keyword: String): ProviderSearchResults
```

- 调用 `ChangqingOpenCatalogApi.search()`；
- 无 client_id 时返回 `ContentUnavailable`，不发请求；
- 网络异常映射为 `ProviderFailureKind.Network`；
- 上游 JSON 契约变化映射为 `ProviderFailureKind.UpstreamContractChanged`；
- 无匹配返回空列表且不伪造 failure。

### 4.2 播放地址重取

```kotlin
override suspend fun resolve(track: MusicTrack, qualityPolicy: String): PlaybackPayload?
```

搜索结果里的音频 URL 有时效，播放前重新调用详情接口：

```kotlin
const val TRACK_BY_ID_MAX_ATTEMPTS = 3
const val TRACK_BY_ID_RETRY_DELAY_MS = 300L
```

重试只处理公开 API 偶发空结果，不复用旧链接、不伪造地址。取消异常原样抛出。

### 4.3 统一 Track 与许可边界

`providerTags` 包含：

```text
changqing-independent
open-catalog
cc:<标准许可>
license-url:<原始许可链接>
coverage:open-catalog-alternative
```

许可口径保持保守：

```kotlin
downloadLicense = false
downloadPermissionStatus = DownloadPermissionStatus.UNKNOWN
licenseVerifiedAt = null
```

原因：作品带 CC 许可，不等于本项目当前的下载方式已获得平台授权。因此只开放播放解析，不把“可播放”扩大成“可下载 / 可商用 / 可再分发”。

## 5. 真实验证

真实测试是 opt-in，只有设置环境变量才执行：

```text
FUOE_REAL_VERIFY=1
```

桌面测试使用 `Proxy.NO_PROXY` 做直连取证，只做：

1. 真实 API 搜索；
2. 歌曲详情重取；
3. 音频 URL HTTP Range 请求；
4. 校验状态码、Content-Type 与 Content-Range。

实测输出：

```text
[REAL] search id=2268631 name=Open Road artist=The Phillip Traum Group license=http://creativecommons.org/licenses/by-nc-nd/3.0/
[REAL] resolve id=2268631 audioHost=prod-1.storage.jamendo.com
[REAL] audio HTTP=206 type=audio/mpeg range=bytes 0-15/4994827 bytes=16
```

结论：公开 API 搜索、详情重取、音频 Range 响应在本次桌面直连环境成立。

边界：这不等于实际播放、Android 网络、中国大陆家庭宽带或移动网络验收，也不等于默认启用。

## 6. 测试覆盖

| 测试 | 覆盖点 |
|---|---|
| `ChangqingIndependentProviderTest` | 搜索映射、标签、CC 许可、播放前重取、失败分类、无凭据不发请求 |
| `ChangqingIndependentProviderRealApiTest` | opt-in 真实搜索、详情、HTTP 206 Range |
| `ChangqingIndependentProviderRegistrationTest` | 生产注册存在；不在 `DEFAULT_ENABLED_PROVIDER_IDS`；不抢占默认顺序 |

Mock 测试关键断言：

```kotlin
assertEquals("changqing-independent:2268631", track.id)
assertTrue(track.providerTags.contains("open-catalog"))
assertTrue(track.providerTags.contains("cc:BY-NC-ND"))
assertEquals(DownloadPermissionStatus.UNKNOWN, track.license?.downloadPermissionStatus)
assertTrue(payload.url.contains("fresh=1"), "播放前必须重新取地址")
```

## 7. 默认启用策略

`ChangqingIndependentProviderFactory` 已进入生产 `factories(dynamic)`，但：

```kotlin
assertFalse(providerId in DEFAULT_ENABLED_PROVIDER_IDS)
assertFalse(providerId in DEFAULT_PROVIDER_ORDER_IDS)
```

这是有意的：生产注册解决“代码链路是否存在”，默认启用解决“是否可被普通用户默认使用”。后者还需要真实设备、目标网络、持续播放、kill-switch 与灰度回滚证据，当前未提供。

## 8. 未解决项

1. Android 真机播放未验证；
2. 中国大陆家庭宽带与移动网络未验证；
3. 网络切换恢复未验证；
4. “开放曲库替代”与用户期待的原曲库覆盖差距需要在 UI 中明示；
5. CC BY-NC-ND 曲目的展示与分享边界需要产品侧确认。

## 9. 安全结论

- 未执行任何第三方脚本；
- 未复制长青历史脚本代码；
- 未复用会员绕过、SVIP、混淆或卡密逻辑；
- 未硬编码 client_id；
- 未放宽安装策略、Gateway、SSRF 或域名白名单；
- 未把长青 JS 的 `STATIC_BLOCKED` 状态改成可用；
- 未默认启用 `changqing-independent`（**已被 K6.5 推翻，见下方纠正说明**）。

## 11. K6.5 纠正说明

本节记录 K6.4 之后被 K6.5 推翻的结论，避免旧文档口径与当前代码冲突：

| K6.4 表述 | K6.5 现状 |
|---|---|
| 使用 Jamendo API v3.0 | 已整改为 Audius 公开 API v1，不再调用 Jamendo，与既有 `jamendo` Provider 曲库不再重复 |
| `ChangqingIndependentProviderFactory(dynamic.jamendoClientId)` | 不再接收 `jamendoClientId`，只接收可选 `appName` |
| `changqing-independent` 不在 `DEFAULT_ENABLED_PROVIDER_IDS` / `DEFAULT_PROVIDER_ORDER_IDS` | 已进入两者，并进入 `PROVIDER_DEFAULTS_ADDED_IN_V2`，老用户经 v2 一次性迁移补入 |
| 未取得默认启用资格 | 已完成真实搜索 / URL 重取 / Range 音频响应 / 本机 ffmpeg 解码验证，按 K6.5 规则默认启用；设备侧仍未验收 |

详见 `docs/k6-5-changqing-remediation.zh-CN.md` 与 `docs/k6-5-default-enable-migration.zh-CN.md`。

## 12. 提交记录

- 代码与主体文档提交：`c5e06b0190b5d39e6d8c6c1159661fa58ab08de6`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
