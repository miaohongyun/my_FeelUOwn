# K6.9 · Internet Archive 音频地址安全校验报告

## 1. 背景

K6.8 的 `ChinesePopCatalogApi` / `ChineseHistoricalCatalogApi` 直接用元数据里的 `d1/d2/server + dir + 文件名` 拼接音频地址，且播放请求依赖客户端自动重定向，存在以下风险：

- 恶意或异常元数据可把音频地址指向任意主机、IP 字面量、localhost、非预期端口或带用户信息的 URL；
- `dir` 或文件名可包含路径穿越、反斜线、控制字符或异常编码；
- 只校验初始 URL 无法防止 3xx 跳转到非授权主机；
- 直接信任 `d1/d2/server` 拼接方式会依赖可能变化的存储节点。

## 2. 实现

新增 `provider/community/.../InternetArchiveUrlSecurity.kt`：

### 2.1 主机与地址校验

- `ALLOWED_IA_HOST` 使用完整主机名边界正则：
  `^(?:archive\.org|www\.archive\.org|ia\d{2,6}\.(?:us|ca)\.archive\.org|dn\d{2,6}\.(?:us|ca)\.archive\.org)$`
  不做 `contains` 判断，`archive.org.evil.example` 等一律拒绝。
- `validateInternetArchiveStorageHost`：只接受纯主机名，拒绝空白、控制字符、`/`、`\`、scheme、端口、用户信息和 IP 字面量。
- `validateInternetArchiveUrl`：
  - 仅允许 `https`；
  - 主机必须在白名单；
  - 端口只允许默认 443（`-1` 或 `443`）；
  - 拒绝 URL 用户信息段；
  - 拒绝控制字符、反斜线、`%2e%2e` / `%2f` / `%5c` 编码；
  - `requireDownloadPath=true` 时要求路径为 `/download/{identifier}/{file}`，且 identifier 符合 `IA_IDENTIFIER`。
- `IA_IDENTIFIER = ^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`。

### 2.2 路径与文件名校验

- `validateInternetArchiveDir`：只接受 `/数字/items/identifier`，且末尾 identifier 必须与条目 identifier 一致；拒绝 `..`、反斜线、控制字符和异常编码。
- `buildInternetArchiveDownloadUrl`：拒绝非法 identifier、空/超长文件名、`/`、`\`、`..`、控制字符和异常编码；统一构造官方永久地址 `https://archive.org/download/{identifier}/{percentEncode(fileName)}`，不再依赖 `d1/d2/server` 拼接。

### 2.3 播放前逐跳校验

- `validateInternetArchiveAudioUrl`：
  - 初始 URL 必须通过 `requireDownloadPath=true` 校验；
  - 最多跟踪 3 次重定向，每次 `HEAD` 请求后校验 3xx 的 `Location` 必须是 HTTPS 且主机在白名单；
  - 最终响应必须是 200 或 206；
  - 超时/网络异常/非法 Location 一律返回 `false`，不回退到未校验地址；
  - 客户端必须配置 `followRedirects = false`。
- 四个 Provider（`yiyin-chinesepop`、`xinghai-historical`、`suyin-audiomusic`、`music-downloader-v6-legal`）的 `resolve()` 均使用独立的 `followRedirects = false` 客户端调用该校验，失败返回 `null`（由上层按播放失败处理）。

## 3. 接入点

| 文件 | 改动 |
|---|---|
| `ChinesePopCatalogApi.kt` | 元数据校验 identifier、存储主机、`dir`；音频地址改用 `buildInternetArchiveDownloadUrl` |
| `ChineseHistoricalCatalogApi.kt` | 同上 |
| `OpenCollectionCatalogApi.kt` | 同上，并增加 collection 精确匹配与许可白名单 |
| `YiyinChinesePopProvider.kt` / `XinghaiHistoricalProvider.kt` | `resolve()` 播放前逐跳校验 |
| `K69NewProviders.kt` | 新 Provider 的 `resolve()` 同样逐跳校验 |

## 4. 测试覆盖

`K69InternetArchiveSecurityAndRightsTest`（7 用例，全部通过）：

- 合法 IA 存储节点 `ia801809.us.archive.org`、`dn720303.ca.archive.org` 通过；
- `archive.org.evil.example`、`127.0.0.1`、`localhost` 拒绝；
- 合法 `dir` `/0/items/53196-2` 通过；`/0/items/../secret`、`/0\items\53196-2`、`/0/items/%2e%2e` 拒绝；
- 合法 `/download/{id}/{file}` 通过；恶意域名、`http`、用户信息段、非 443 端口拒绝；
- 构造地址拒绝 `../escape`、`../a.mp3`、`a\b.mp3`、控制字符；
- MockEngine 合法重定向 `archive.org/download → ia801809.us.archive.org` 通过；
- MockEngine 跨主机重定向到 `evil.example` 拒绝。

## 5. 真实网络证据

本机代理 `127.0.0.1:7897`，非直连、非中国大陆网络：

| Provider | 条目 | 音频响应 | 解码 |
|---|---|---|---|
| `suyin-audiomusic` | `104YouAreThePoltergeist::104.mp3`（PDM 1.0） | Range 206，`audio/mpeg`，16 字节 | ffmpeg 10 秒通过 |
| `music-downloader-v6-legal` | `ElDolorDeLaAmadaPerdidaInstrumentalDanielTriunfo::El dolor de la amada perdida ( Instrumental) - Daniel Triunfo.ogg`（PDM 1.0） | Range 206，`application/ogg`，16 字节 | ffmpeg 10 秒通过 |
| `xinghai-historical` | `53196-2 张锐-光明行（一）.wav`（BY-NC-ND） | Range 206，`audio/x-wav`，16 字节 | ffmpeg 10 秒通过 |

真实请求均从 `https://archive.org/download/...` 出发，经逐跳校验后到达存储节点，说明官方永久地址 + 重定向校验链路在真实网络可用。

## 6. 残留边界

- `validateInternetArchiveAudioUrl` 的请求超时依赖注入的 `HttpClient` 的 `HttpTimeout` 配置；生产客户端已配置超时，测试 Mock 客户端不依赖真实超时。
- 未实现 DNS 重绑定防护（依赖 HTTPS 证书校验与主机名白名单）。
- 未对 `files[].name` 做 RFC 3986 全量字符白名单，但已拒绝路径分隔符、`..`、控制字符和关键百分号编码，并用 `percentEncode` 构造 URL。
- 未执行设备侧网络抓包或中国大陆网络验证。

## 7. 结论

Internet Archive 音频地址已从“拼接存储节点”改为“官方永久下载地址 + 严格主机/路径校验 + 播放前逐跳重定向校验”，恶意主机、路径穿越、非法重定向均有 Mock 测试覆盖，真实网络链路验证通过。该安全策略未关闭现有网络安全限制。
