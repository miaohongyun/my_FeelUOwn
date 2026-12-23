# K6.20-F 官方平台兜底体验

- 日期：2026-12-23
- 目标：App 内没有可用完整播放来源时，给用户一个明确、可控、不欺骗的出口 —— 由用户主动点击打开官方音乐平台的公开页面（网页或 App），**不自动打开、不偷偷跳转、不伪装 App 内播放成功、不计入真实播放成功率**。
- 涉及代码：`core/model/.../OfficialPlatformLinks.kt`、`core/model/.../CatalogPresentation.kt`、`shared/.../feature/search/SearchScreen.kt`；测试：`OfficialPlatformLinksTest.kt`、`UnifiedCatalogSearchAdapterTest.kt`。

## 1. 能力实现（F1）

### 1.1 `OfficialPlatformLinks`（`core/model`）

- 平台扩展为 9 个：`BILIBILI`、`APPLE_MUSIC`、`SPOTIFY`、`YOUTUBE_MUSIC`，K6.20 新增 `NETEASE`（网易云音乐）、`QQ_MUSIC`（QQ 音乐）、`KUWO`（酷我音乐）、`KUGOU`（酷狗音乐）、`MIGU`（咪咕音乐）。
- `search(platform, query)`：生成各平台官方搜索页（HTTPS、查询串按 UTF-8 百分号编码）：
  - 网易云 `https://music.163.com/#/search/m/?s=<q>&type=1`
  - QQ 音乐 `https://y.qq.com/n/ryqq/search?w=<q>&t=song`
  - 酷我 `https://www.kuwo.cn/search/list?key=<q>`
  - 酷狗 `https://www.kugou.com/yy/html/search.html#searchType=song&searchKeyWord=<q>`
  - 咪咕 `https://music.migu.cn/v3/search?keyword=<q>`
- `detail(platform, rawId)`：已知平台歌曲 ID 时生成公开分享页，ID 必须通过正则校验（`NUMERIC_ID`/`SONG_MID`/`FILE_HASH`/`BV_ID`），不合法返回 null：
  - 网易云 `https://music.163.com/song?id=<id>`
  - QQ 音乐 `https://y.qq.com/n/ryqq/songDetail/<mid>`
  - 酷我 `https://www.kuwo.cn/play_detail/<id>`
  - 酷狗 `https://www.kugou.com/song/#hash=<hash>`
  - 咪咕 `https://music.migu.cn/v3/music/song/<id>`
- `fallbackForTrack(providerId, trackId, title, artist)`：为不可播歌曲生成兜底链接 —— 优先用所属平台的公开分享页（从 `providerId` 或聚合身份 `<source>:<platform>:<songId>` 推断平台与歌曲 ID），平台未知或 ID 形态不符时退回官方搜索页（未知平台默认网易云音乐搜索）；标签统一「在官方音乐平台打开」。
- `validateOfficialUrl`：仅 HTTPS、无空白、无 `@` userinfo、主机命中 9 个平台官方主机白名单（`music.163.com`、`y.qq.com`、`www.kuwo.cn`、`www.kugou.com`、`music.migu.cn`、`www.bilibili.com`/`player.bilibili.com`/`search.bilibili.com`/`m.bilibili.com`、`music.apple.com`、`open.spotify.com`、`music.youtube.com`/`www.youtube.com`/`youtube.com`/`youtu.be`）。
- `openMode(link, clientPlatform)`：Android → `ANDROID_APP_OR_BROWSER`（系统按官方链接处理，未装 App 时打开官方网页）；iOS → `IOS_UNIVERSAL_LINK`；Desktop → `DESKTOP_BROWSER`；未校验链接 → `WEB_FALLBACK`。不生成 App Scheme，不携带任何用户 Cookie/Token。
- B 站保留官方播放器链接（`bilibiliOfficialPlayer`，仅发现/跳转，不提取音频），符合「视频平台只做发现与官方跳转」边界。

### 1.2 统一曲库展示（`CatalogPresentationMapper`）

- `CatalogTrackCard` 新增 `officialFallbackUrl`：当 `!playable && officialExternalUrl == null` 时，用主来源（排除 `local`）的 `providerId`/`trackId` 与歌名/歌手调用 `fallbackForTrack` 生成。
- 状态文案：不可播且非试听时由「暂不可播放」改为「**暂时没有可用播放来源**」；试听为「仅试听，不是完整歌曲」；有官方来源为「仅可查看官方来源」。不显示 API、后端域名、HTTP 状态码或开发者术语（F2）。
- 已有 `officialExternalUrl`（B 站/官方发现来源）优先于兜底链接。

### 1.3 搜索结果界面（`SearchScreen.CatalogTrackRow`）

- 可播歌曲：显示「播放」按钮（不变）。
- 不可播歌曲：若存在 `officialExternalUrl` 或 `officialFallbackUrl`，显示 **「在官方音乐平台打开」** 文本按钮；`onClick` 中 `runCatching { uriHandler.openUri(officialUrl) }` 由用户主动点击触发；无链接时不显示按钮。
- **不自动打开**：没有任何 `LaunchedEffect`/自动跳转逻辑；**不计入播放成功**：该按钮不改变 `playable` 状态、不写播放记录、不进入播放成功率统计。

## 2. 统计口径（F3）

| 口径 | 说明 | 本次 200 条实测数字 |
|---|---|---|
| App 内完整播放成功 | 严格身份命中 + 完整音频流获取 + 非试听（见覆盖报告） | **176/200（88.0%）** |
| 仅搜索不可播 | 严格身份命中但无完整线路 | 3 首（E1-085、E2-024、E2-056） |
| 无严格身份命中 | 搜索请求成功但未通过严格身份约束，不生成歌曲卡片 | 21 首（13 搜索方式 + 6 翻唱/Remix + E1-087、E2-023） |
| 官方跳转兜底（不计入播放成功） | 不可完整播放歌曲对应的官方页面入口 | 24 首（3 首可生成平台分享页；21 首不生成卡片，见第 4 节限制） |

- 跳转成功与 App 内完整播放**分开统计**：本轮未执行真实点击/打开验证（桌面无 Android 真机、无自动化点击），只通过单元测试验证链接生成、主机白名单与编码；报告中不把任何跳转计为播放成功。

## 3. 自动化测试

| 测试 | 覆盖点 |
|---|---|
| `OfficialPlatformLinksTest.k620_chinesePlatformSearchLinksUseOfficialHostsAndEncodeQuery` | 5 个中文平台搜索链接均为官方主机、HTTPS、查询串正确编码（含中文/空格） |
| `OfficialPlatformLinksTest.k620_detailLinksOnlyAcceptValidIdsAndNeverCarryCredentials` | 合法 ID 生成官方分享页；非法 ID（含路径/查询/空白/userinfo）返回 null；链接不含 `@`、cookie、token |
| `OfficialPlatformLinksTest.k620_fallbackForTrackPrefersPlatformShareLinkThenSearch` | 已知平台+合法 ID 优先分享页；ID 非法或平台未知退回官方搜索页（默认网易云） |
| `UnifiedCatalogSearchAdapterTest.unregisteredProviderIsConservativelyNotPlayable` | 不可播卡片状态文案为「暂时没有可用播放来源」且带官方搜索兜底链接（`https://music.163.com/#/search/m/?s=...`） |

## 4. 限制与未执行项

1. **未做真机/桌面点击打开验证**：链接生成与校验有单元测试；实际打开官方 App/网页的行为依赖系统 `UriHandler`，未在 Android 真机或 iOS 上验证（K6.18/K6.19 真机环境缺失延续）。
2. **无严格身份命中的 21 条查询**：不生成歌曲卡片（不伪造身份），因此界面不显示逐曲「在官方音乐平台打开」按钮；`OfficialPlatformLinks.search` 已提供逐平台官方搜索链接能力，但本轮未在「无结果」界面增加全局「去官方平台搜索」入口 —— 如实记录为后续可补充项。
3. 官方页面结构/可用性由各平台控制，链接仅指向公开页面，不抓取其内容、不提取音频流。
