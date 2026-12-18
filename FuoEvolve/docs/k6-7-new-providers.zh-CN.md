# K6.7 新增 Provider 接口、来源、许可与实现说明

日期：2026-12-18
模块：`provider/community`、`shared`（生产注册与默认配置）

## 1. 总览

| Provider ID | 展示名 | 对应目标 | 默认启用 | 来源 | 许可 | 下载门禁 |
|---|---|---|---|---|---|---|
| `changqing-internetarchive` | 长青中文增强 · Internet Archive 开放曲库 | 长青 | 是（v4） | Internet Archive 公开搜索与元数据 | 条目级 `licenseurl`：标准 CC / Public domain mark | `downloadLicense=false`、`UNKNOWN` |
| `tongyi-wikimedia` | 统一音乐源替代 · Wikimedia Commons 中文传统音频 | 统一音乐源 | 是（v4） | Wikimedia Commons MediaWiki Action API | 文件 `extmetadata`：Public domain / 标准 CC | `downloadLicense=false`、`UNKNOWN` |
| `yuningxi-incompetech` | 玉宁熙替代 · Incompetech 开放曲库 | 玉宁熙 | 是（v4） | Incompetech `pieces.json` | 站点 FAQ 明示 CC BY 4.0 | `downloadLicense=false`、`UNKNOWN` |
| `fish-music-openmusicarchive` | Fish-Music 替代 · Open Music Archive 公有领域录音 | Fish-Music | 是（v4） | Open Music Archive 公开检索页（POST 表单） | 逐条 Public Domain / 标准 CC | `downloadLicense=false`、`UNKNOWN` |
| `fish-music-openverse` | Fish-Music 替代 · Openverse 开放音频聚合 | Fish-Music | **否（仅注册）** | Openverse 公开音频聚合 API | 逐条 `license` / `license_url`（请求 cc0/pdm/by/by-sa） | `downloadLicense=false`、`UNKNOWN` |

以上 Provider 均为独立端点、独立解析器、独立来源身份；不读取、不执行、不移植任何历史 BLOCKED 脚本，不使用登录、会员、付费、DRM、卡密或硬编码凭据。

## 2. 共享网络与编码工具

文件：`provider/community/src/commonMain/kotlin/org/feeluown/mobile/provider/community/CommunityHttpSupport.kt`

- `fetchCommunityText(client, url, timeoutMillis, headers, maxBytes)`：GET 公开文本，`withContext(Dispatchers.Default)` + `withTimeoutOrNull`，有界读取 `ProviderBodyLimits.JSON_BYTES`（512 KiB）；`CancellationException` 原样上抛；非 2xx 与 `TooLarge` 归为 `CommunityFailure.Upstream`，网络异常/超时归为 `Network`。
- `fetchCommunityFormText(...)`（K6.7 新增）：`application/x-www-form-urlencoded` POST，表单键值全部 `percentEncode`，禁止注入额外字段；同样有界读取与失败分类。
- `percentEncodePath(path)`（K6.7 新增）：逐段编码路径并保留 `/`，用于 Open Music Archive 含空格的音频文件名。
- `decodePercent(value)`（K6.7 新增）：解码路径/曲目键；非法 `%` 原样保留，不抛异常。
- `parseStandardCcLicense(url, codeHint)`：只识别 BY / BY-SA / BY-NC / BY-NC-SA / BY-ND / BY-NC-ND / CC0；非标准许可返回 null，调用方保守处理。
- `ccLicenseDisplayName(code)`：CC0 显示 `CC0`，其它显示 `CC BY` 等，避免 `CC CC0`。

## 3. 逐项实现说明

### 3.1 `changqing-internetarchive`

文件：
- `InternetArchiveCatalogApi.kt`
- `ChangqingInternetArchiveProvider.kt`

接口：
- 搜索：`GET https://archive.org/advancedsearch.php?q=...&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=subject&fl[]=licenseurl&rows=20&page=1&output=json`
- 元数据：`GET https://archive.org/metadata/{identifier}`

实现要点：
- 搜索查询：`mediatype:audio AND licenseurl:* AND (中文音乐语境 10 词) AND (title:(扩展词) OR subject:(扩展词)) AND NOT identifier:jamendo-*`；参数全部编码。
- 解析搜索：兼容 `title`/`creator`/`subject` 为数组或字符串；无 `licenseurl` 丢弃；`identifier` 以 `jamendo-` 开头丢弃（避免与 Jamendo 重复）。
- 解析元数据：`d1`/`d2`/`server` 与 `dir` **只从响应顶层读取**（真实接口如此），缺失返回空、不猜地址；只收 `.mp3/.ogg/.oga/.m4a/.wav` 且 `source != derivative` 的原始文件。
- 音频地址：`https://{server}{dir}/{percentEncode(fileName)}`。
- 搜索展开前 8 个条目；按 `relevanceScore(关键词, 曲名/艺人/专辑/文件名/主题) + hasCjk(曲名) ? 2 : 0` 排序；分数为 0 丢弃；最多 20 条。
- 曲目键：`identifier::fileName`；`resolve()` 重新请求 `/metadata/{identifier}`，取同文件名或首个可播放文件，最多 2 次尝试、间隔 250ms。
- 请求头：`User-Agent: FeelUOwn-K6.7-Chinese-Catalog/1.0`（搜索、元数据、音频 payload 均带）。
- 标签：`changqing-internetarchive`、`internet-archive`、`target:changqing`、`coverage:chinese-open-catalog`、`source-identity:internet-archive:{id}`、`original-file:{fileName}`、`cc:{CODE}`。
- 许可：`licenseSource=internet-archive:metadata:licenseurl`；`playLicense = 标准 CC 或 Public domain mark`；`commercialUseAllowed = 标准 CC 且不含 NC`；`derivativesAllowed = 标准 CC 且不含 ND`；`redistributionAllowed = 标准 CC`；下载字段固定 false/UNKNOWN。
- 失败映射：`Network → ProviderFailureKind.Network`，`Upstream → UpstreamContractChanged`，异常 → `Unknown`。

### 3.2 `tongyi-wikimedia`

文件：
- `WikimediaCommonsCatalogApi.kt`
- `TongyiWikimediaProvider.kt`

接口：
- `GET https://commons.wikimedia.org/w/api.php?action=query&generator=categorymembers&gcmtitle=Category:Chinese%20traditional%20music&gcmnamespace=6&gcmlimit=50&prop=imageinfo&iiprop=url|mime|size|extmetadata&iiextmetadatafilter=LicenseShortName|LicenseUrl|Artist|UsageTerms&format=json`
- 补充搜索：`generator=search` + `gsrsearch=扩展词 filetype:audio`（最多取前 3 个扩展词）
- 播放前重取：`action=query&pageids={pageId}&prop=imageinfo...`

实现要点：
- 解析 `query.pages`：跳过 `missing`、非 `audio/*` MIME、非 `https://upload.wikimedia.org/` 地址；`extmetadata` 取 `value` 字段并做 HTML 实体/标签清理。
- 合并分类与搜索：按 `pageId` 去重；按 `relevanceScore` 排序；仅保留 `score > 0 || hasCjk(name)`。
- 曲目键：`pageId`；`resolve()` 按 pageId 重新取 `imageinfo`。
- **请求头**：搜索、重取与音频 payload 均携带 `User-Agent: FeelUOwn-K6.7-Commons-Catalog/1.0`；实测 Java 默认 UA 会被 Commons 返回 HTTP 403。
- 标签：`tongyi-wikimedia`、`wikimedia-commons`、`target:tongyi`、`coverage:chinese-traditional-open-audio`、`source-identity:commons:{pageId}`、`commons-title:{title}`、`cc:{CODE}`。
- 许可：`licenseSource=commons:imageinfo:extmetadata`；Public domain 或标准 CC 才 `playLicense=true`；下载 false/UNKNOWN。
- 失败映射同共享分类。

### 3.3 `yuningxi-incompetech`

文件：
- `IncompetechCatalogApi.kt`
- `YuningxiIncompetechProvider.kt`

接口：
- 目录：`GET https://incompetech.com/music/royalty-free/pieces.json`（约 881 KiB，1,443 首；单独上限 2 MiB）
- 音频：`https://incompetech.com/music/royalty-free/mp3-royaltyfree/{percentEncode(fileName)}`

实现要点：
- 解析 JSON 数组：`title`、`filename`、`length`（`mm:ss`/`hh:mm:ss` 转秒）、`instruments`、`genre`、`bpm`、`description`、`feel`、`uploaded`、`isrc`。
- 搜索：关键词经 `ChineseQuerySupport.expand`，对 `title`（精确 12 / 包含 8）、`instruments`（7）、`description`（4）、`feel`（3）打分；分数为 0 丢弃；按分降序再按标题；按文件名去重；最多 20 条。
- 曲目键：`percentEncode(fileName)`；`resolve()` 解码文件名后重新拉取目录匹配，最多 2 次尝试、间隔 250ms。
- 标签：`yuningxi-incompetech`、`incompetech`、`open-catalog`、`target:yuningxi`、`coverage:chinese-instruments-instrumental`、`source-identity:incompetech:{isrc 或 fileName}`、`license:cc-by-4.0`、`cc:BY`。
- 许可：`licenseType=CC BY`，`licenseUrl=https://creativecommons.org/licenses/by/4.0/`，`licenseSource=incompetech:faq:cc-by-4.0`，署名模板保留作者/曲名/来源/许可链接；`playLicense=true`；下载 false/UNKNOWN。
- 中文能力如实标注：只有中国民族器乐，无中文人声/歌词。

### 3.4 `fish-music-openmusicarchive`

文件：
- `OpenMusicArchiveCatalogApi.kt`
- `FishMusicOpenMusicArchiveProvider.kt`

接口：
- 搜索：`POST https://www.openmusicarchive.org/search.php`，表单 `keyword` / `searchterm`（`SongTitle` 与 `Artist` 各一次） / `Submit=Search`
- 音频：`https://www.openmusicarchive.org/{percentEncodePath(audioPath)}`

实现要点：
- 解析 HTML：按 `<p align="left">` 分块，取 `</p>` 前内容；解析 `bodytitles`（艺人）、`bodytrackname`（曲名）、`href="audio/....mp3"`、`License:` 链接、`Duration:`（`mm'ss"` 或 `m:ss`）。
- 只收 Public domain（URL 含 `public_domain` 或文本含 `public domain`）或标准 CC；未知许可丢弃；`audioPath` 必须位于 `audio/` 且以 `.mp3` 结尾。
- 搜索合并两条 POST 结果：任一成功即继续；两条都失败才返回失败；按 `audioPath` 去重、按相关性排序、最多 20 条。
- 曲目键：`percentEncode(artist)|percentEncode(title)|percentEncode(audioPath)`；`resolve()` 按曲名/艺人重新搜索并匹配同一 `audioPath`，最多 2 次尝试、间隔 250ms。
- 标签：`fish-music-openmusicarchive`、`open-music-archive`、`open-catalog`、`target:fish-music`、`coverage:public-domain-early-recordings`、`source-identity:openmusicarchive:{audioPath}`、`license:public-domain` 或 `license:{name}`、`cc:{CODE}`。
- 请求头：`User-Agent: FeelUOwn-K6.7-OpenMusicArchive/1.0`（音频 payload）。
- 许可：`licenseSource=openmusicarchive:search-page:license`；`playLicense = isPublicDomain || 标准 CC`；下载 false/UNKNOWN。
- 内容如实标注：不含中文曲目。

### 3.5 `fish-music-openverse`（仅注册，不默认启用）

文件：
- `OpenverseAudioCatalogApi.kt`
- `FishMusicOpenverseProvider.kt`

接口：
- 搜索：`GET https://api.openverse.org/v1/audio/?q=...&license=cc0,pdm,by,by-sa&page_size=...`
- 重取：`GET https://api.openverse.org/v1/audio/{id}/`

实现要点：
- 保留聚合来源身份：标签 `source-identity:openverse:{source}`；不把聚合器冒充独立曲库；与 `fish-music-openmusicarchive` 使用不同展示名、不同端点、不同解析器。
- 只收有明确 `license` 与 https `url` 的条目；`duration` 毫秒转秒；未知/非标准许可丢弃。
- 播放前按 id 重取详情。
- 许可：`playLicense = 标准 CC 或 CC0`；下载 false/UNKNOWN。
- 未通过验收原因：本机直连失败；代理匿名检索中文关键词返回 `result_count=0`（此前 HTTP 429）；不在 `DEFAULT_ENABLED_PROVIDER_IDS` 与 `DEFAULT_PROVIDER_ORDER_IDS`。

## 4. 生产注册与默认配置

- `shared/.../ProviderComposition.kt` 注册顺序：既有静态源 → `LxScriptProviderFactory` → `JamendoProviderFactory` → K6.5/K6.6 替代源 → `ChangqingInternetArchiveProviderFactory` → `TongyiWikimediaProviderFactory` → `YuningxiIncompetechProviderFactory` → `FishMusicOpenMusicArchiveProviderFactory` → `FishMusicOpenverseProviderFactory`。
- 默认配置 v4：`DEFAULT_ENABLED_PROVIDER_IDS` 15 个（新增 4 个），`DEFAULT_PROVIDER_ORDER_IDS` 17 个，`CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 4`，`PROVIDER_DEFAULTS_ADDED_IN_V4` 为 4 个新源。
- 所有新 Provider 的 `features` 为空列表，不提供登录/会员/下载能力；仅作为搜索与播放来源。
