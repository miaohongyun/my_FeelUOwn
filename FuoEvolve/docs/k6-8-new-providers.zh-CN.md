# K6.8 · 新增 Provider 技术与许可报告

## 1. 总览

| Provider ID | 展示名 | 目标 | 默认启用 | 独立来源 | 许可 | 下载门禁 |
|---|---|---|---|---|---|---|
| `yiyin-chinesepop` | 忆音替代 · Internet Archive 中文流行曲库 | 忆音 | 是（v5） | IA `subject:Mandopop/Cantopop/C-pop` + `licenseurl:*` | 逐条 CC（BY / BY-NC-ND 等）/ 公有领域 | `downloadLicense=false`、`UNKNOWN` |
| `xinghai-historical` | 星海音乐源替代 · Internet Archive 中文历史录音 | 星海 | 是（v5） | IA `collection:78rpm` + 中文语境 + `licenseurl:*` | 逐条 CC BY-NC-ND / CC0 / Public domain mark | `downloadLicense=false`、`UNKNOWN` |

两者均为完整独立 Provider（独立 ID、公开接口、生产注册、测试、来源身份标签），不是把同一曲库换名登记：检索语境（现代流行 vs 78rpm 历史唱片）、许可类型、曲库内容、目标映射均不同。

## 2. `yiyin-chinesepop`（忆音中文流行）

**API**（`ChinesePopCatalogApi.kt`）
- 搜索：`https://archive.org/advancedsearch.php?q=<mediatype:audio AND licenseurl:* AND subject:(Mandopop/Cantopop/C-pop) AND (title/creator/subject 命中查询)> &fl[]=...&rows=20&output=json`。
- 详情/播放前重取：`https://archive.org/metadata/{identifier}`；音频地址来自顶层 `d1/d2/server + dir + file.name`，官方静态 URL。
- 解析：只保留 `licenseurl` 非空条目；过滤 `jamendo-*` 镜像、macOS `._` 分叉文件、derivative 转码、非音频文件。
- 排序：`ChineseQuerySupport.relevanceScore`（精确 12 / 包含 6），score=0 不进结果。
- 认证：无；只用公开匿名接口，不使用历史脚本 Key/Token/Cookie。
- 请求头：显式 `User-Agent: FeelUOwn-K6.8-ChinesePop/1.0`。

**许可与标签**
- `licenseSource = "internet-archive:metadata:licenseurl"`；标准 CC 经 `parseStandardCcLicense` 解析，展示名 `ccLicenseDisplayName`。
- `playLicense = license != null || Public domain`；`downloadLicense=false`、`platformDownloadAllowed=false`、`downloadPermissionStatus=UNKNOWN`。
- `commercialUseAllowed/derivativesAllowed` 按 CC 码中的 NC/ND 判断，不混淆 BY/BY-SA/BY-NC/BY-ND/CC0 语义。
- 标签：`target:yiyin`、`coverage:chinese-pop-vocal`、`source-identity:internet-archive-chinesepop:{id}`、`original-file:{fileName}`、`cc:{code}`。
- 署名写入 `license.attribution`（来源专辑/作者/许可）。

**验证**：真实命中《余生》CC BY 4.0，Range 206 `audio/mpeg`，ffmpeg 10s；王菲/彭羚条目被检索到但如实标注版权归属存疑、不包装成官方授权。

## 3. `xinghai-historical`（星海中文历史录音）

**API**（`ChineseHistoricalCatalogApi.kt`）
- 搜索：`collection:78rpm AND mediatype:audio AND licenseurl:* AND subject:(Chinese/China/Mandarin/Cantonese)`，匹配 title/creator/subject。
- 详情/重取：`/metadata/{identifier}`；过滤与 IA 中文流行相同（含 `.flac` 扩展）。
- 与中文流行来源的区别：78rpm 历史唱片馆藏，内容是早期中文唱片/民族器乐/戏曲，不是现代流行曲目。
- 请求头：`User-Agent: FeelUOwn-K6.8-ChineseHistorical/1.0`。

**许可与标签**
- `licenseSource = "internet-archive:78rpm:licenseurl"`；`downloadLicense=false`、`UNKNOWN`。
- 标签 `target:xinghai`、`coverage:chinese-historical-recording`、`source-identity:internet-archive-78rpm:{id}`。
- 张锐《光明行》(`53196-2`) 确认为 CC BY-NC-ND 4.0；LOC 中文录音条目为 CC0 / Public domain mark。

**验证**：真实搜索 9 个带许可条目；`53196-2` 重取 → Range 206 `audio/x-wav`/`audio/flac` → ffmpeg 10s（本机代理）。

## 4. 稳定性与错误处理（P3）

- 来源身份：两个 Provider 的 `source`、`providerTags` 与 PlaybackPayload 均带真实来源标识，不伪造。
- 搜索/重取流程：`search()` 用 `advancedsearch.php` → 逐条 `/metadata`；`resolve()` 播放前重新取详情构造时效地址，避免旧地址失效。
- 请求头：显式 UA（IA 搜索/重取/Range 均带）。
- 403/404/429/5xx：`fetchCommunityText` 非 2xx → `CommunityFailure.Upstream` → `ProviderFailureKind.UpstreamContractChanged`；DNS/超时 → `Network`；取消原样上抛。
- Range/重定向：`resolve` 给 `audioUrl` 带 UA；验收脚本对静态 URL 做 `Range: bytes=0-15` 得 206；重定向由 HTTP 客户端跟随。
- 有限重试：`resolve` 2 次、间隔 250ms；不无限重试，429 不写成成功。
- 重复曲库：检索语境、目标映射、来源身份标签三者隔离；`jamendo-*` 镜像在两处解析中均排除。
- 许可误判：未声明许可不过滤进结果；标准 CC 解析失败不认定已授权。
- 下载绕过：两源 `downloadLicense=false`、`UNKNOWN`，生产代码无任何在线源 `downloadLicense=true`。

## 5. 生产注册与默认配置

- `ProviderComposition.factories()` 追加 `YiyinChinesePopProviderFactory`、`XinghaiHistoricalProviderFactory`（位于 K6.7 四源之后、Openverse 之前）。
- 默认配置 v5：`PROVIDER_DEFAULTS_ADDED_IN_V5` 两源；新安装 17 默认 / 19 顺序；分段迁移 v4→v5；用户关闭不回补（见默认启用迁移报告）。
