# K6.10 · 实际播放器 GET 重定向安全整改报告

## 1. 问题

K6.9 在解析阶段用 `HEAD` 逐跳校验 Internet Archive（IA）音频地址，但播放器实际发起的 `GET` 由 Ktor 客户端自动跟随重定向。这样存在“HEAD 合法、GET 被换成恶意 Location”的链路缺口：初始 URL 校验不能证明真正到达播放器的最终地址安全。

## 2. 实现

### 2.1 受控 GET 逐跳校验

`InternetArchiveUrlSecurity.kt` 新增 `resolveInternetArchiveAudioUrl()`：

- 客户端必须 `followRedirects = false`，使用 `prepareGet { ... }.execute { ... }` 逐跳处理；
- 初始 URL 与每一跳 `Location` 都经过 `validateInternetArchiveUrl()`：仅 HTTPS、IA 主机完整边界白名单、仅 443 端口、无用户信息、无控制字符/反斜线/编码穿越；
- `resolveRedirectLocation()` 处理绝对、相对（`//host/path`、`/path`、`./`、`../`）与缺失/异常 Location；规范化 `.` / `..`；
- 使用 `visited` 集合检测循环，最多 `maxRedirects + 1` 跳（默认 3 跳），超限返回 `Rejected`；
- 最终响应必须 200/206，Content-Type 必须为音频或二进制流，路径必须指向受支持的音频扩展名；
- 读取响应体前取消：`response.bodyAsChannel().cancel(null)`，避免下载完整音频；
- 结果 `IaAudioResolution.Allowed(finalUrl, statusCode, contentType)` 或 `Rejected(reason)`，失败不回退未校验地址。

### 2.2 播放边界固定最终地址

- `PlaybackPayload` 新增 `urlResolvedByControlledNetwork`（默认 `false`），标记播放地址已经由受控网络解析并固定。
- `INTERNET_ARCHIVE_PROVIDER_IDS` 覆盖 5 个 IA 来源；`isInternetArchivePlaybackSource()` 按来源 ID 判断是否进入受控路径。
- `resolveInternetArchivePlaybackUrl(client, payload)`：非 IA 来源原样返回；IA 来源重新走一遍受控 GET，校验成功后把 `url` 替换为最终地址并置 `urlResolvedByControlledNetwork=true`；即使 payload 已标记固定，也重新校验，防止旧 payload 被篡改。
- `KotlinProviderRepository.resolveTrack()` 与 `resolveWithQualityPolicy()` 的应用层解析出口均调用上述函数，使用独立于 `ProviderHttpClient` 的 `followRedirects=false` 客户端；上层播放失败转移与 Provider 选择不绕过该边界。
- Android `FuoPlaybackService.createMediaSource()` 的 `DefaultHttpDataSource.Factory` 改为 `setAllowCrossProtocolRedirects(false)`，不允许播放器自动跟随未审查的跨协议跳转；桌面播放器仍使用已固定的最终地址。
- 未关闭已有 SSRF / 网络 Gateway 限制；`INTERNET_ARCHIVE_URL_SECURITY` 的主机白名单与路径校验保持原样。

## 3. 测试覆盖

`K69InternetArchiveSecurityAndRightsTest` 与 `K67CommunitySearchToPlaybackFlowTest` 新增/更新：

| 场景 | 期望 |
|---|---|
| HEAD 合法、GET 跳到 `evil.example` | 拒绝；请求列表不出现恶意主机 |
| HEAD 与 GET 返回不同 Location | 以 GET 实际链路为准并拒绝恶意目标 |
| 相对 `Location`（`/x.mp3`、`//host/x.mp3`、`../x.mp3`） | 正确解析后再校验，不绕过主机白名单 |
| 多跳合法链 | 全部通过后固定最终地址 |
| 循环跳转 | 检测 `visited` 并拒绝 |
| 跨非授权主机 / 非 HTTPS / 私有地址 / localhost / 异常端口 | 拒绝 |
| 允许主机上的非音频路径、异常 Content-Type | 拒绝 |
| 合法音频最终响应 | 返回最终地址与 206/`audio/mpeg` |
| 已标记 `urlResolvedByControlledNetwork` 的 payload 被改成恶意地址 | 应用层二次校验仍拒绝 |
| 非 IA 来源 payload | 原样返回，不受 IA 限制 |

`internetArchiveSearchResolveFlowsThroughProductionRepository` 断言生产 Repository 返回 `urlResolvedByControlledNetwork=true` 且请求路径为 `https://archive.org/download/chinese-instrumental-music/...`。

## 4. 真实网络证据

本机代理 `127.0.0.1:7897`（`remote=127.0.0.1`），非直连、非大陆网络：

- `suyin-audiomusic`：`resolve host=archive.org`，Range 206 `audio/mpeg` 16 字节，ffmpeg 10 秒通过；
- `music-downloader-v6-legal`：`resolve host=archive.org`，Range 206 `audio/mpeg` 16 字节，ffmpeg 10 秒通过；
- `xinghai-historical`：新权利规则下条目被隔离，未做音频请求，符合“隔离条目不进入普通播放”。

原始日志：`docs/evidence/k6-10/real-k69-new-providers.log`、`docs/evidence/k6-10/real-k68-chinese-sources.log`。

## 5. 边界与未解决项

- 校验的是 Desktop/KMP 播放解析链；Android 播放器仅通过禁用跨协议重定向配合，未做真机/模拟器抓包验收。
- 校验不能证明上游内容合法；权利准入仍由 `evaluateIaRights()` 独立负责。
- 设备专项与中国大陆网络留待 13 目标全部完成后的最终专项。
