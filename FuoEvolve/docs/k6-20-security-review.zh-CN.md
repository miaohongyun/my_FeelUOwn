# K6.20-H 安全与合规审计

- 日期：2026-12-23
- 范围：K6.20 全部新增/修改代码（`provider/publicweb`、`provider/runtime` 聚合调度、`core/model` 官方外链与展示、`shared` 注册与搜索界面）与 `docs/evidence/k6-20/` 证据目录。
- 基线：`work/android-community-discovery`，HEAD `69fd691f996c3a7ed6de705f300729595d657760`（K6.19）；K6.18/K6.19 报告与证据未改动。
- 约束：不放宽 TLS/SSRF；不关闭证书校验；不新增不必要明文 HTTP；不在日志输出凭据与完整敏感 URL；不将用户凭据写入公开配置；不新增会员/付费/DRM 绕过。

## 1. 结论总览

| 检查项 | 结论 | 依据 |
|---|---|---|
| 传输安全（TLS/证书/明文） | **PASS** | 未改动 `AndroidManifest.xml`、`network_security_config.xml`、任何 keystore/local.properties；新增 API 全部 HTTPS |
| SSRF 与 URL 策略 | **PASS** | 新上游返回的音频地址统一经 `AggregateUrlPolicy.validateOrUpgradeAudioUrl` 校验（HTTPS-only 或白名单 CDN 升级）；302 手动读取 Location；响应体有界读取 |
| 凭据与秘密 | **PASS** | 新 Provider 无任何内嵌凭据；需卡密/账号的后端全部隔离；证据目录已脱敏（无 IP/device/凭据/真实 URL query） |
| 日志 | **PASS** | 新增代码无 `println`/`Log`/`Logger`；notes 不含 URL 与凭据 |
| 平台规则与授权边界 | **PASS** | 不绕过会员/付费/登录/DRM/卡密；不提取 B 站视频音频；试听隔离；不执行/移植历史 BLOCKED 脚本 |
| 官方跳转安全 | **PASS** | 仅 HTTPS + 9 个官方主机白名单；ID 正则校验；拒绝 userinfo/空白；不生成 App Scheme、不携带凭据 |
| 自动化安全相关测试 | **PASS** | 新增 17 个用例覆盖 302 升级、非白名单拒绝、用户关闭来源不探测、同上游去重、官方链接编码/主机校验等（详见第 8 节） |

## 2. 传输安全（TLS / 证书 / 明文 HTTP）

1. **未放宽系统网络安全配置**：`git diff --name-only` 不含 `androidApp/` 下任何文件；`androidApp/src/main/res/xml/network_security_config.xml` 保持 K6.19 原样（`base-config cleartextTrafficPermitted="true"` 为既有局域网自建曲库兼容配置，K6.18 已记录为已知问题，本轮**未改动、未扩大**域名清单）。
2. **未关闭证书校验**：新增/修改代码无 `trustAll`、`X509TrustManager`、`HostnameVerifier`、`sslContext`、`UserTrust` 等字样（静态检索为空）。
3. **新增上游 API 全部 HTTPS**：
   - `https://api.xunhuisi.store/API/QQMusic/Song.php`
   - `https://api.bileizhen.top/api/netease`
   - `https://yy.kxwa.top/lx/api/`
   - 新 Provider 源码中不存在任何 `http://` 字面量。
4. **音频地址白名单与升级**：`AggregateUrlPolicy.validateOrUpgradeAudioUrl` 只接受 HTTPS 音频地址；HTTP 音频地址仅在主机属于审核白名单 `AUDIO_HTTPS_UPGRADE_HOSTS` 时升级为 HTTPS 后放行（网易云 `m701/m702/m801/m802.music.126.net`、QQ `ws.stream.qqmusic.qq.com`、`isure.stream.qqmusic.qq.com`、`isure6.stream.qqmusic.qq.com`，K6.20 新增 `fsandroid.tx.kugou.com`）。升级仅改变 scheme，不改变主机与路径；升级后仍按 HTTPS-only 规则校验。K6.20 实测星海酷狗返回 `http://fsandroid.tx.kugou.com/...`，升级 HTTPS 后 Range `bytes=0-1023` 返回 206 真实音频字节（见 `coverage-cases.json`）。

## 3. SSRF 与 URL 策略

1. **API 地址校验保留**：`AggregateUrlPolicy.apiRejectionReason(url, allowedHosts)` 与 `dangerousTargetReason` 未放宽；新增后端均以明确主机白名单声明，不接收用户输入的主机。
2. **302 跳转不自动跟随**：`PublicWebBackends.Executor` 构造 `client.config { followRedirects = false }`；`bileizhen` 后端手工读取 `Location`，经 `validateOrUpgradeAudioUrl` 校验通过才作为候选，否则返回 `INVALID_AUDIO_URL`（对应 `PublicWebProviderTest` 中 `bileizhen 拒绝非白名单音频主机` 用例）。
3. **响应体有界读取**：`safeGet()` 使用 `readProviderBodyBounded(response, maxResponseBytes = 512 * 1024)`，超限返回 `BoundedBodyRead.TooLarge` → `SOURCE_UNAVAILABLE`，避免恶意/异常大响应耗尽内存。
4. **超时**：新 Provider 请求统一 `withTimeoutOrNull(8.seconds)`，与聚合调度器 8s 超时一致；不无限重试。
5. **不进行限流规避**：调度器对 `429` 进入 `RATE_LIMITED` 并尊重 `Retry-After`，冷却期内不请求上游（健康探测也不触发上游）；不做 IP 轮换、代理切换、并发冲击。

## 4. 凭据与秘密

1. **新 Provider 零内嵌凭据**：`PublicWebBackends.kt` 仅包含公开 API 主机与参数，不含任何 API Key、Cookie、Token、卡密、会员凭据；`chksz-api`、`lzmhhh-qq`、`yaohud-api`、`ikunshare-api` 等需凭据/卡密的后端一律隔离为 `DisabledNeedsCredential`，不发起请求。
2. **拒绝内嵌秘密的来源**：脚本内嵌秘密的 `yuafeng-api`、`huibq-onrender`、`hyw-music` 标记 `RejectedEmbeddedSecret`，台账 notes 仅写「值已脱敏不复制进 App」，不复制任何秘密字面值。
3. **自动化守护**：`PublicWebProviderTest` 用正则 `(api[_-]?key|token|secret|password)\s*[=:]\s*\S+` 扫描全部后端 notes，断言不存在赋值型秘密；同时断言台账不含 `gdstudio`/`vkeys` 底层键（避免重复上游混入）。
4. **证据脱敏**：
   - 覆盖率证据中播放 URL 仅保留 `scheme://host`（`audioHost`），移除路径、query、vkey、token；`coverage-cases.json`、`failed-samples.json`、`quality-evidence.json` 均不含完整播放地址。
   - 探测类证据已移除响应正文、请求头、`auth`/`ip`/`device_id` 字段；客户端 IP 已替换为 `<redacted-client-ip>`；响应预览改为脱敏摘要。
   - 全目录扫描：`docs/evidence/k6-20/` 中不存在 `117.160.*`、`device_id`、`untrusted-no-auth`、`vkey=`、`api_key=` 等敏感串。
5. **不写用户凭据**：本轮未新增任何凭据存储或配置项；`ProviderCredentialStore` 未改动。

## 5. 日志

- 新增/修改的 `commonMain` 代码无 `println`、`Log.`、`Logger`、`printStackTrace`。
- 后端失败原因使用枚举 `AggregateFailureKind` 与固定文案，不拼接上游 URL；`AggregateResolutionFailure` 的 `detail` 来自固定常量或已校验字段。
- 既有 `AggregateUrlPolicy.redact` 与 `SensitiveUrlLog` 脱敏逻辑未放宽。

## 6. 平台规则与授权边界

1. 不绕过会员/付费/登录/DRM/卡密；不引入需用户账号 Cookie 或第三方卡密的后端。
2. 不将试听当完整曲目：`xunhuisi` 返回试听地址或声明码率 < 256kbps 时按 `PREVIEW_ONLY` 隔离（`PublicWebProviderTest` 有对应断言）；`vkeys` v2 30s 试听与 `oiapi` 试听在 K6.19 已隔离。
3. 不把 B 站/YouTube 等视频音频提取为通用播放源：`OfficialPlatformLinks` 仅生成官方页面链接，`bilibiliOfficialPlayer` 仅用于发现/跳转。
4. 不执行、不移植、不反混淆历史 BLOCKED 脚本；LX Music 18 个脚本仅做静态审计（`lx-static-audit.json`），未复制代码与秘密。
5. 新增 3 个上游（`xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`）公开使用条款均未核实，按 B 类处理：**仅注册、默认不启用**，需用户显式开启；不默认启用任何未验证来源。

## 7. 官方跳转安全

- `OfficialPlatformLinks.validateOfficialUrl`：仅允许 `https://`、无空白、无 `@` userinfo、主机命中 9 个平台官方主机白名单（`music.163.com`、`y.qq.com`、`www.kuwo.cn`、`www.kugou.com`、`music.migu.cn`、`www.bilibili.com`/`player.bilibili.com`/`search.bilibili.com`/`m.bilibili.com`、`music.apple.com`、`open.spotify.com`、`music.youtube.com`/`www.youtube.com`/`youtube.com`/`youtu.be`）。
- `detail()` 对平台歌曲 ID 做正则校验（`NUMERIC_ID`、`SONG_MID`、`FILE_HASH`、`BV_ID`），不合法返回 null，防止路径注入/开放重定向。
- 查询串由 `encodeQuery` 按 UTF-8 字节百分号编码，不拼接未转义输入。
- 不生成 App Scheme、不携带任何用户 Cookie/Token；`openMode` 返回 `ANDROID_APP_OR_BROWSER`/`IOS_UNIVERSAL_LINK`/`DESKTOP_BROWSER`，由系统按官方链接处理。
- 界面只在用户点击「在官方音乐平台打开」时调用 `LocalUriHandler.openUri`（`runCatching` 包裹），不自动打开、不偷偷跳转。

## 8. 自动化安全相关测试

| 测试类 | 用例 | 覆盖点 |
|---|---|---|
| `AggregateSchedulerTest`（`provider/runtime` desktopTest） | K6_20 限流立即进入 RATE_LIMITED 并尊重 Retry-After | 429 冷却与 Retry-After 取最大值 |
| 同上 | K6_20 冷却到期前健康探测不触发上游且到期后可 half-open 恢复 | 冷却期零上游调用；用户关闭来源不探测 |
| 同上 | K6_20 用户关闭的后端不参与调度且健康探测不会重新启用 | 显式关闭不回补 |
| 同上 | K6_20 同一底层上游在一次解析中只尝试一次 | upstreamKey 去重（多适配器同一 API 不重复请求） |
| 同上 | K6_20 十一类播放失败分类映射完整且用户文案不暴露技术细节 | 失败分类与文案 |
| `PublicWebProviderTest`（`provider/publicweb`） | 台账 4 个启用后端 / 3 个 upstreamKey / 无 gdstudio、vkeys / notes 无赋值型秘密 | 秘密与去重 |
| 同上 | bileizhen 302 跳转升级 HTTPS + 非白名单拒绝 | URL 策略 |
| 同上 | xunhuisi 试听隔离、xinghai 403 AUTH_REQUIRED、同 upstreamKey 只尝试一次、用户关闭来源 DISABLED 且 probeBackend 返回 null | 试听隔离/风控/用户开关 |
| `OfficialPlatformLinksTest`（`core/model`） | k620_chinesePlatformSearchLinksUseOfficialHostsAndEncodeQuery / k620_detailLinksOnlyAcceptValidIdsAndNeverCarryCredentials / k620_fallbackForTrackPrefersPlatformShareLinkThenSearch | 官方主机白名单、编码、ID 校验、不携带凭据 |
| `K620PublicWebRegistrationTest`（`shared`） | 注册、非默认启用、非默认顺序、能力保守声明 | 默认关闭 |
| `UnifiedCatalogSearchAdapterTest`（`shared`） | unregisteredProviderIsConservativelyNotPlayable | 不可播文案与官方搜索兜底链接 |

## 9. 遗留风险与说明

1. **5 个可用播放上游均无公开使用条款**（`ThirdPartyPublicUnverified`，B 类），因此全部不默认启用；这是产品合规边界，不是安全漏洞。
2. **`base-config cleartextTrafficPermitted="true"`** 为 K6.18 已记录的既有配置（局域网 Navidrome/Alist/WebDAV 兼容），本轮未改动；收窄需真机 + 局域网环境验收。
3. **测试环境**：自动化测试使用 MockEngine 与桌面 JVM；真实网络探测经本地代理出网，非中国大陆直连、非 Android 真机。
4. **证据目录**中的 `xinghai` 公开 notice 文本含其官方版本提示 URL（`https://zrcdy.dpdns.org/lx/vers.php`），为上游公开响应内容，非秘密。
