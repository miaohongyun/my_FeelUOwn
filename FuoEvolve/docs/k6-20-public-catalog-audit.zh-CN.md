# K6.20-D 公开音乐目录与独立服务审计（含候选评分）

- 日期：2026-12-23
- 范围：Audius、Jamendo、Internet Archive、Wikimedia Commons、Bilibili、用户自有 Navidrome/WebDAV/Subsonic，以及「其他公开目录」评估。
- 探测方式：桌面真实网络（本机直连失败时经本机代理重试），低频单请求，记录状态码、结果条数与样本元数据；不下载整曲、不批量抓取。
- 原始记录：`docs/evidence/k6-20/public-catalog-probe.json`（已脱敏）。
- 重要口径：**不把欧美独立音乐数量当作中文现代流行覆盖**；用户自有服务器只能作为可选高级扩展，不能当作普通用户零配置主方案。

## 1. 逐来源审计

### 1.1 Audius（`api.audius.co` / discovery provider）

| 项目 | 结果 |
|---|---|
| 探测 | 4 条中文查询（周杰伦 / 平凡之路 朴树 / 邓紫棋 / 陈奕迅）均 HTTP 200，返回 4–5 条 |
| 中文歌曲数量与比例 | 搜索结果均为**用户上传**：如「周杰伦-断了的弦」artist「Jay 周杰伦」、「朴树 - 平凡之路 - DJ版」artist「huichen」、「G.E.M. 邓紫棋 - Fallin(live版)」artist「ruby」、「陈奕迅 - 明年今日 自製伴奏」artist「Kin」；播放量 0–972 |
| 现代中文流行覆盖 | **不可作为合法覆盖**：标题/艺人由上传者自填，包含 DJ 版/伴奏/现场，授权状态不明，无法区分原版录音 |
| 是否可搜索 | 是（公开 API） |
| 是否可完整播放 | 技术上可（公开 API 返回流地址） |
| 是否可验证音质 | 仅声明级；无法验证来源母带 |
| 是否需用户配置 | 否 |
| 是否适合默认集成 | **否**：① 已存在 FuoEvolve 既有 Provider `changqing-independent`（K6.5 改用 Audius 公开 API），属重复上游；② 用户上传内容授权不明，不能计为中文现代流行合法覆盖 |
| 结论 | 不新增、不计入中文覆盖；保留既有 Provider 现状 |

### 1.2 Jamendo（`api.jamendo.com`）

| 项目 | 结果 |
|---|---|
| 探测 | 未带 `client_id` 请求返回 `code 5 Invalid Client Id Error: Your credential is not authorized` |
| 中文现代流行覆盖 | 0（CC 授权独立音乐为主，中文现代流行极少） |
| 是否可搜索/完整播放 | 需注册 `client_id` 后可用；FuoEvolve 已有 `provider/jamendo`（需 `jamendoClientId` 配置） |
| 是否需用户配置 | **是**（client_id 属用户/开发者凭据） |
| 是否适合默认集成 | **否**（C 类：需自有凭据；且不覆盖中文现代流行） |
| 结论 | 不新增；不改变既有 `provider/jamendo` 的按需配置语义 |

### 1.3 Internet Archive（`archive.org`）

| 项目 | 结果 |
|---|---|
| 探测 | 本机直连 `ECONNREFUSED`（网络受限）；经本机代理 `advancedsearch.php?q=平凡之路` HTTP 200，`numFound=5517`，返回样本为中文有声书/文学（如「職場的誘惑（下）」「五年計劃」），非现代中文流行歌曲 |
| 中文歌曲数量与比例 | 现代中文流行歌曲≈0；历史中文录音/开放馆藏存在（FuoEvolve 已在 K6.7/K6.8/K6.9 接入 `changqing-internet-archive`、`yiyin-chinese-pop`、`xinghai-historical`、`suyin-audio-music`、`v6-legal-download` 等） |
| 是否可搜索/完整播放 | 是（公开 API，已有既有 Provider 实现） |
| 是否需用户配置 | 否（但本机直连受限，需代理或网络可达） |
| 是否适合默认集成 | **否（重复上游 + 不覆盖现代中文流行）** |
| 结论 | 不新增；不计入 K6.20 新增可播放中文歌曲 |

### 1.4 Wikimedia Commons（`commons.wikimedia.org`）

| 项目 | 结果 |
|---|---|
| 探测 | 本机直连 `UND_ERR_CONNECT_TIMEOUT`；经本机代理第一次 `cirrussearch-too-busy-error`，重试 HTTP 200，`totalhits=125`，返回 `File:Burnus sulla spalla.jpg`、`File:CADAL07005224 五年計劃.djvu` 等非音乐文件 |
| 中文现代流行覆盖 | 0（全文搜索非音乐元数据检索；内容以历史录音/开放素材为主） |
| 是否可搜索/完整播放 | 已有 FuoEvolve `tongyi-wikimedia` Provider（K6.7 接入，经代理验收） |
| 是否适合默认集成 | **否（重复上游 + 不覆盖现代中文流行）** |
| 结论 | 不新增 |

### 1.5 Bilibili（`api.bilibili.com` / `search.bilibili.com`）

| 项目 | 结果 |
|---|---|
| 探测 | 公开搜索「平凡之路 朴树」HTTP 200 `code 0` 返回 5 条视频（含「【4K Hi-Res】平凡之路-朴树」等，含 bvid/author/duration）；第二次「周杰伦 晴天」返回 HTTP 412 `code -412 request was banned`（风控） |
| 中文音乐搜索质量 | 中：视频标题/UP 主/翻唱/搬运混杂，非授权曲库；但作为「发现」入口有价值 |
| 原创/授权内容发现 | 有原创音乐 UP 主与官方 MV，但授权状态需逐条判断 |
| 官方播放器跳转 | 已实现：`OfficialPlatformLinks.bilibiliOfficialPlayer(bvid)` → `player.bilibili.com`，`webFallbackUrl` → `www.bilibili.com/video/{bvid}`；另有 `provider/bilibili` 只读发现 |
| 是否允许自动提取音频 | **否**：K6.20 明确禁止将 B 站视频音频自动提取为通用下载/播放源 |
| 是否适合默认集成 | **仅 D 类（发现与官方跳转）**；不计入 App 内完整播放成功率 |
| 结论 | 维持 D 类；本次新增中文平台官方搜索/分享链接时一并纳入「在官方音乐平台打开」兜底 |

### 1.6 用户自有 Navidrome / WebDAV / Subsonic

| 项目 | 结果 |
|---|---|
| 性质 | 用户自有曲库服务，需要用户自行部署/配置服务器地址与账号（MusicFree 插件 `navidrome` / `webdav` / `airsonic` 亦属此类） |
| 中文现代流行覆盖 | 取决于用户自有曲库，不能计入产品自带覆盖 |
| 是否可完整播放 | 是（自有服务器返回原始文件） |
| 是否需用户配置 | **是**（C 类：可选高级扩展） |
| 是否适合默认集成 | **否**：不能作为普通用户零配置主方案；不默认启用 |
| 结论 | 仅记录为 C 类可选高级扩展；K6.20 不新增默认配置项，不改变既有本地音乐链路 |

### 1.7 其他公开目录（ccMixter / open.audio / FMA / Openverse 等）

- ccMixter（`stellarwave-independent`）、open.audio（`yuanli-independent`）、FMA（`changqing-fma`）、Openverse（仅注册未默认启用）均为 FuoEvolve 既有 Provider（K6.5–K6.7 接入），**均为欧美开放/独立音乐，中文现代流行覆盖≈0**，属重复上游。
- 本轮不新增此类来源。

## 2. 候选来源评分（B5 权重）

权重：中文现代流行覆盖 30% · 完整播放 25% · 独立上游 15% · 稳定性与可维护性 15% · 公开许可使用条件清晰度 10% · 音质证据 5%。
各项按 0–10 分打分后加权，满分 100；**不能因支持 FLAC 字段提高音质评分**；无法确认授权/使用条件的来源不得进入生产默认启用名单。

| 候选 | 覆盖(30%) | 完整播放(25%) | 独立上游(15%) | 稳定性(15%) | 许可清晰(10%) | 音质证据(5%) | 加权总分 | 分类 | 是否默认启用 |
|---|---|---|---|---|---|---|---|---|---|
| `xunhuisi-store`（QQ 320k AAC） | 8 | 8 | 8 | 5 | 2 | 4 | **67.5** | B | 否 |
| `bileizhen-top`（网易云 mp3/FLAC） | 7 | 7 | 7 | 4 | 2 | 7 | **60.5** | B | 否 |
| `gdstudio-api-php`（K6.19） | 7 | 7 | 7 | 2 | 2 | 5 | **56.5** | B（低频） | 否 |
| `xinghai-kxwa`（网易云+酷狗） | 7 | 7 | 4 | 5 | 2 | 4 | **56.0** | B | 否 |
| `vkeys-api`（K6.19） | 5 | 6 | 7 | 3 | 2 | 5 | **49.5** | B（低频） | 否 |
| Navidrome / WebDAV / Airsonic（自有） | 0 | 8 | 5 | 8 | 8 | 6 | 50.5（不可比） | C | 否（可选高级） |
| Audius | 1 | 5 | 2（已存在） | 7 | 1 | 3 | **31.5** | E（用户上传授权不明） | 否 |
| Jamendo | 0 | 5 | 2（已存在） | 6 | 5 | 3 | **31.0** | C（需 client_id） | 否 |
| Internet Archive | 0 | 5 | 1（已存在） | 4 | 6 | 2 | **27.0** | 重复/不覆盖 | 否 |
| Bilibili | 5 | 0 | 1（已存在） | 3 | 3 | 1 | **24.5** | D（发现/跳转） | 否（仅跳转） |
| Wikimedia Commons | 0 | 3 | 1（已存在） | 3 | 7 | 2 | **21.5** | 重复/不覆盖 | 否 |

评分说明：

- `xunhuisi-store` 覆盖与完整播放最高（QQ 音乐 320k AAC，3 曲 Range 206），但公开条款不清晰（2 分）拉低总分，只能 B 类。
- `bileizhen-top` 是唯一有**完整 FLAC 流解码证据**（44.1kHz/16bit，ffmpeg rc=0）的新上游，但脚本注释提示有超时样本、稳定性只有 4 分。
- `xinghai-kxwa` 覆盖 wy+kg，但 `service=unified` 表明是聚合实现、是否二次代理未公开，独立上游只得 4 分；notice 声明 QPS 限制。
- `gdstudio` 稳定性 2 分（K6.19 批量 0 成功，Cloudflare 521/429）；`vkeys` 覆盖 5 分、稳定性 3 分（34 条风控）。
- **没有任何候选在「公开许可使用条件清晰度」上达到及格线**：因此 K6.20 没有任何新增 A 类来源，默认启用集合保持不变。

## 3. 结论

1. 公开音乐目录（Audius / Jamendo / Internet Archive / Wikimedia Commons / ccMixter / open.audio / FMA / Openverse）**均不能提供可合法默认集成的中文现代流行完整曲目**；其中多数还是 FuoEvolve 既有 Provider 的重复上游。
2. Bilibili 只保留为发现与官方跳转（D 类），不自动提取视频音频；`OfficialPlatformLinks` 已在 K6.20 扩展支持网易云/QQ/酷我/酷狗/咪咕官方搜索页与公开分享页。
3. 用户自有 Navidrome / WebDAV / Subsonic 仅 C 类可选高级，不计入零配置主方案。
4. 候选评分最高的是 B 类的 `xunhuisi-store`（67.5）、`bileizhen-top`（60.5），均只注册不默认启用；**没有 A 类新来源**。
