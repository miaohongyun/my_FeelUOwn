# K6.25 包 D + 包 C 安全：零配置直达、Android DNS 与明文策略取舍

> 基线 `452dc0244afe099c069399dda32aba28e80b2484`，分支 `work/android-community-discovery`。

## 1. 新装免 3 页向导直达主界面搜索

- `shared/src/commonMain/.../app/AppState.kt:116`：`onboardingCompleted: Boolean = true` 成为新装默认。
- `shared/src/commonMain/.../app/AppRoot.kt:60`：`shouldShowOnboarding(state) = state.isInitialized && !state.onboardingCompleted` —— 仅当用户显式未完成初始配置时才展示 3 页引导，否则直接进 `AppShell` 主界面搜索。
- 单测：`shared/src/commonTest/kotlin/org/feeluown/mobile/app/K625ZeroConfigOnboardingTest.kt`、`feature/onboarding/.../K625OnboardingPreferencesTest.kt`、`OnboardingFeatureTest.kt`（显式未完成仍弹出，偏好保留）。

## 2. 综合搜索源精简与渐进上屏

文件：`shared/src/commonMain/.../feature/search/SearchProviderSelection.kt`

- `searchProviderIdsForFeature()`：全部启用搜索源，默认 `[stellarwave-aggregate, netease, qqmusic, bilibili]`（按来源搜索时仍可选网易/QQ）。
- `comprehensiveSearchProviderIdsForFeature()`：默认新装且 `enabledProviderIds == DEFAULT_ENABLED_PROVIDER_IDS` 时过滤 `DEFAULT_REDUNDANT_NATIVE_PUBLIC_SEARCH_PROVIDER_IDS = setOf("netease", "qqmusic")`，得 `[stellarwave-aggregate, bilibili]`；用户自定义来源集合时不覆盖其选择。
- 三端组合根（`AndroidAppContainer.kt`、`DesktopAppHost.kt`、`IosAppHost.kt`）的 `createSearchFeatureController` 与 `createUnifiedCatalogSearchService` 共 6 处改用 `comprehensiveSearchProviderIdsForFeature()`，默认综合搜索不再与原生网易/QQ 重复并发公开搜。
- **渐进上屏**：`feature/search/.../SearchFeature.kt` 在 `SearchScope.All` 中为每个来源 `async` 挂 `invokeOnCompletion`，任一来源完成即投递事件到 `Channel<() -> Unit>(Channel.UNLIMITED)`，由单一子协程顺序执行增量合并与 `publishIncremental()` 更新 UI（避免使用 JVM 专属 `synchronized` 导致 iOS 编译失败，同时不丢中间快照）；全部 `await` 完成后 `close()` channel 并 `join()` 收集协程保证最终态一致；用 `generation == searchGeneration` 保护旧查询迟到结果不覆盖新关键词，主聚合返回即可见，不必等补充源。
- 单测：`SearchProviderSelectionTest`、`K625SearchMergeBestMatchesTest`（默认综合搜索不调用原生 netease/qqmusic）、`SearchFeatureTest`（渐进上屏与 generation 保护）。

## 3. 主聚合歌词跨平台兜底

文件：`provider/stellarwave/.../StellarWaveProvider.kt:468`

- 自带网易 / QQ 平台 ID 时直接用已知 ID 拉歌词（`hasDirectLyricId` 为真时跳过 `recoverPlatformIds`，不触发 4 平台关键词搜索补全）；
- 其它平台（酷狗/酷我/咪咕等）才走 `recoverPlatformIds(track)` 跨平台搜索补全网易 / QQ ID，再分别 `fetchNeteaseLyric(songId)` / `fetchQqLyric(songMid)` 兜底。
- 单测：`provider/stellarwave/.../K625StellarWaveLyricsTest.kt`（MockEngine + 缓存，自带 ID 只发 1 次歌词请求）。

## 4. 未开脚本来源不后台跑社区脚本发现 Worker

文件：`androidApp/src/main/kotlin/org/feeluown/mobile/AndroidBackgroundWorkerPolicy.kt`

- `shouldScheduleScriptWorkers(enabledProviderIds)` 仅在启用集合含 `lxscript` / `script` / `*-script` / `script-*` 时为真；默认 4 个来源（主聚合 + netease + qqmusic + bilibili）均不依赖脚本，返回 `false`。
- `scheduleScriptWorkersIfNeeded(...)` 返回实际 enqueue 次数（0 或 2），便于 JVM 单测断言；`AndroidAppContainer.kt:55` 在组合根接线。
- 单测：`androidApp/src/test/kotlin/org/feeluown/mobile/K625AndroidSafetyTest.kt`。

## 5. Release `versionName` 对齐新 HEAD 短 SHA

`androidApp/build.gradle.kts`：

```kotlin
val gitVersionName = explicitVersionName
    ?: ciReleaseVersionName
    ?: gitOutput("rev-parse", "--short=7", "HEAD")
    ?: "0.1.0"
```

提交后自动读取新 HEAD 短 SHA，不再出现旧 `01af58f`。APK 实测值见最终汇报第 6 项。

## 6. Android 真实 suspend DNS 注入与 IPv4/IPv6 fail-closed

- `androidApp/src/main/kotlin/org/feeluown/mobile/AndroidDnsInjection.kt`：`systemDnsResolver` 在 `Dispatchers.IO` 上调用 `InetAddress.getAllByName(host)` 返回全部 A/AAAA 记录；`install()` 把它注入 `AggregateUrlPolicy.dnsResolver` 并设 `dnsTimeoutMs = 1500L`。`AndroidAppContainer.kt:42` 在组合根调用 `install()`。
- `provider/runtime/.../AggregateUrlPolicy.kt`：`dnsResolver: suspend (String) -> List<String>`；同步入口只做字面量与白名单，生产路径用 `*WithDns` suspend 入口；`isUnsafeIpv6` 覆盖 `::`、`::1`、`fe80::/10`、`fc00::/7`、`ff00::/8`、`::ffff:` IPv4-mapped，叠加 IPv4 私网/回环/链路本地/保留段；DNS 超时或解析失败均 fail-closed 拒绝。
- `resolveRedirectLocation` 支持去点段、保端口、`//host` 相对重定向、拒绝非 http(s) scheme，逐跳复用 `*WithDns` 校验。
- 单测：`AggregateUrlPolicySecurityTest.kt`（IPv4/IPv6 私网/ULA/链路本地/IPv4-mapped 与混合记录、RFC 相对重定向）、`AggregateSchedulerTest.K6_24 DNS 解析到私网 IP 被拒绝且重定向链逐跳校验`、`K625AndroidSafetyTest`（组合根注入非空证明）。

## 7. 明文 `network_security_config.xml` 策略取舍（P2 非阻塞保留）

`androidApp/src/main/res/xml/network_security_config.xml` 保留 `<base-config cleartextTrafficPermitted="true" />` 及局域网/投屏/审核 CDN 白名单域配置。

- **为何不在此阶段收窄**：K6.22 网络安全静态审计已确认生产音频出站全部走 `AggregateUrlPolicy` 白名单 HTTPS 或审核 CDN 明文升级 HTTPS，未关闭 TLS、未信任用户 CA、未新增放宽域名；但 DLNA/局域网投屏与本地曲库 HTTP 访问依赖明文 `base-config`，收窄到按域白名单需要真机 + 局域网投屏环境验收，当前 `adb devices` 为空（`device-check.log`），无真机验证条件。
- **取舍**：作为 P2 非阻塞项保留现状并写入本报告，不在 K6.25 做未经真机验证的收窄，避免破坏局域网投屏与本地曲库功能；K6.26 在具备真机 + 局域网环境后收敛为域白名单。
