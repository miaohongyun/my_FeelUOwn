# K6.24-06 安全与凭据审计

## 一、出站白名单与 SSRF

- `AggregateUrlPolicy.apiRejectionReason`：出站 API 仅 HTTPS、强制 host 白名单；拒绝 localhost、IPv6 字面量、私网/回环/链路本地/保留 IPv4（含各类归一化变体）、非标准端口、userinfo。
- `@Volatile var dnsResolver`：生产由 `AndroidAppContainer.init` 与 `DesktopAppHost.init` 注入系统 DNS 解析，对域名解析后的全部 IP 逐一校验，防 DNS 重绑定/内网域名解析。
- `validateOrUpgradeAudioUrl`：音频 CDN 明文 http 仅在 `AUDIO_HTTPS_UPGRADE_HOSTS` 白名单主机内升级为 https，其余拒绝；不改全局 `cleartextTrafficPermitted`。
- `validateRedirectChain`：最多 5 跳、逐跳 HTTPS/SSRF 校验、禁止 HTTPS→HTTP 降级；`KtorStreamPreflightProbe.probe` 手动执行受控重定向链并关闭客户端自动重定向。

## 二、跨域凭据剥离

- `sanitizeCdnHeaders`（`AggregateScheduler.kt` 顶层函数）与 `sanitizeCdnHeadersForPlayer`（`PlaybackMediaSourcePolicy.kt`）均只保留 `Referer`/`User-Agent`，剔除 `Cookie`/`Authorization`。
- `FuoPlaybackService.createMediaSource` 使用清洗后的请求头，`StellarWaveProvider` 的 `PlaybackPayload.headers` 下发 `audio.cdnHeaders`（已清洗）。
- 日志 URL 统一经 `AggregateUrlPolicy.redact` / `summarizePlaybackUrl` 脱敏，不打印完整签名 URL、token 或 Cookie。

## 三、确定性与真实网络测试证据

- `provider/runtime/src/desktopTest/.../AggregateUrlPolicySecurityTest.kt`：DNS 返回 `127.0.0.1` / `10.0.0.5` / `192.168.1.2` / `169.254.169.254` / `0.0.0.0` 时校验拒绝；重定向第二跳解析到内网 IP 拒绝；HTTPS→HTTP 降级拒绝；超过 5 跳拒绝；`redact` 对 `?token=abc123&sign=xyz` 输出不含 `abc123`/`xyz`。
- `provider/runtime/src/desktopTest/.../StreamPreflightProbeTest.kt`：`acceptsValidAudioWithMagicBytesAndRangeHeader` 与 `rejectsUnsafeUrlAndStripsCredentialHeaders` 验证预检只带 Range 与清洗后头且环回地址被拒。
- `androidApp/src/test/.../PlaybackMediaSourcePolicyTest.kt`：`cdnHeadersStripCredentialsAndKeepReferer` 验证凭据头剥离。
- 真实网络 30 首脚本 `scripts/k6-24-real-network-verify.py` 只输出 `host` 与 `sha256_12` URL 指纹，不落完整签名 URL；经本机代理出网，明确标注非大陆直连。

## 四、凭据、脚本与 UI 文案边界

- 统一后端池 6 个后端 `credentialRequirement = None`，未内置任何第三方 Cookie/密钥/脚本秘密字面值；用户手动登录凭据继续走 `ProviderCredentialStore` 持久化，不出现在日志、异常文案、报告或 commit message。
- 本阶段未打包内置长青脚本资产（见 `01-backend-inventory-and-coverage.md`）；`LicensedCatalogAdmissionPolicy` 仍只作台账/测试用途，未接生产。
- 主聚合与公开网络/全豆要 Provider 的 `NAME` 已移除「（合规聚合）」内部术语；普通用户 UI 不再出现该字样。
