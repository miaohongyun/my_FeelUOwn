# K6.9 · 新增 Provider 技术与许可报告

## 1. 新增 Provider 总览

| 项目 | 溯音替代 | V6 合法下载 |
|---|---|---|
| Provider ID | `suyin-audiomusic` | `music-downloader-v6-legal` |
| 显示名称 | 溯音替代 · Internet Archive audio_music 开放馆藏 | 音乐下载器 V6 合法下载 · Internet Archive 公有领域音频 |
| 目标 | `suyin` | `music-downloader-v6` |
| 上游 | `https://archive.org` | `https://archive.org` |
| 馆藏 | `audio_music` | `opensource_audio` |
| 检索式 | collection + mediatype + licenseurl + publicdomain/zero + format:MP3 + 查询词 | 同上，但 collection 为 `opensource_audio` |
| 许可白名单 | `CC0`、`Public Domain Mark` | `CC0`、`Public Domain Mark` |
| 下载 | 不开放（`downloadLicense=false`、`UNKNOWN`） | 仅明确公有领域开放（`ALLOWED_PERSONAL`），其余拒绝 |
| 标签 | `target:suyin`、`coverage:open-music-collection`、`source-identity:internet-archive-audio-music:$id` | `target:music-downloader-v6`、`coverage:legal-download`、`source-identity:internet-archive-opensource-audio:$id` |
| User-Agent | `FeelUOwn-K6.9-SuyinAudioMusic/1.0` | `FeelUOwn-K6.9-V6LegalDownload/1.0` |
| 超时 | 14 秒 | 14 秒 |
| 元数据重试 | 最多 2 次，间隔 250ms | 最多 2 次，间隔 250ms |
| 错误分类 | `Network` / `Upstream` / `Unknown` | 同左 |
| 生产注册 | `ProviderComposition` | `ProviderComposition` |
| 默认启用 | v6 默认集 | v6 默认集 |
| 源码 | `OpenCollectionCatalogApi.kt` + `K69NewProviders.kt` | 同左 |

## 2. 与现有来源的去重

| 现有 Provider | 馆藏/范围 | 与新增的关系 |
|---|---|---|
| `yiyin-chinesepop` | `subject:Mandopop/Cantopop/C-pop` | 不同检索维度；K6.9 起商业录音隔离 |
| `xinghai-historical` | `collection:78rpm` | 不同馆藏（历史唱片） |
| `changqing-internetarchive` | K6.7 民族器乐/校园民歌语境 | 不同检索语境 |
| `tongyi-wikimedia` | Wikimedia Commons | 不同上游 |
| `suyin-audiomusic` | `audio_music` | 本阶段新增 |
| `music-downloader-v6-legal` | `opensource_audio` | 本阶段新增，功能为逐曲合法下载 |

两个新增 Provider 虽然都来自 Internet Archive，但馆藏不同、检索式不同、来源标签不同、下载策略不同，不是同一曲库换 ID。

## 3. 技术要点

### 3.1 搜索与元数据

- 搜索接口：`advancedsearch.php`，返回 identifier 列表后逐个读取 `/metadata/{identifier}`；
- 元数据解析要求：
  - identifier 符合 `IA_IDENTIFIER`；
  - `collection` 必须包含目标馆藏；
  - 许可必须是 `CC0` 或 `Public Domain Mark`；
  - 含 `copyright status unknown` / `all rights reserved` 排除；
  - 存储主机、`dir`、文件名均通过安全校验；
  - 过滤 macOS `._` 资源分叉与 derivative 转码；
  - 构造官方永久下载地址 `https://archive.org/download/{identifier}/{fileName}`。
- 搜索相关性：使用 `ChineseQuerySupport.relevanceScore` 对查询词排序，结果保留上游标题、作者、专辑、文件名与许可。

### 3.2 播放解析

- `resolve()` 只接受本 Provider 前缀的 `id`；
- 重新拉取元数据（避免使用过期音频地址）；
- 调用 `validateInternetArchiveAudioUrl` 逐跳校验重定向（最多 3 跳，`followRedirects=false`）；
- 返回 `PlaybackPayload`，显式携带 `User-Agent` 与 `source`。

### 3.3 许可与下载

- `playLicense` 仅在 `playable`（许可已知且权利状态 `VERIFIED_OPEN`）时为 true；
- 溯音：`downloadLicense=false`、`UNKNOWN`、`personalCopyAllowed=false`、`platformDownloadAllowed=false`；
- V6：仅公有领域条目 `downloadLicense=true`、`ALLOWED_PERSONAL`，其余 `UNKNOWN`；下载决策统一走 `evaluateDownloadPermission()`；
- 署名信息包含来源、作者、原始文件名、许可名称与许可 URL。

## 4. 测试

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `K69NewProvidersTest` | 4 | 两个 Provider 搜索/解析/标签/许可；下载门禁；CC BY 不入库 |
| `K69NewProvidersRealApiTest` | 2（opt-in） | 两个 Provider 真实搜索 → 元数据 → Range 206 → ffmpeg 10 秒 |
| `K69CommunityProviderRegistrationTest` | 5 | 生产注册、默认 v6、工厂互异、矩阵、证据边界 |
| `K69InternetArchiveSecurityAndRightsTest` | 7 | URL 安全、重定向、许可与权利链 |

全量测试与构建结果见 `k6-9-test-and-build-report.zh-CN.md`。

## 5. 真实网络证据

代理 `127.0.0.1:7897`（`remote=127.0.0.1`），非直连、非中国大陆网络：

| Provider | 样本 | 许可 | Range | Content-Type | 解码 |
|---|---|---|---|---|---|
| `suyin-audiomusic` | `104YouAreThePoltergeist::104.mp3` | Public Domain Mark 1.0 | 206，16 字节 | `audio/mpeg` | ffmpeg 10s |
| `music-downloader-v6-legal` | `ElDolorDeLaAmadaPerdidaInstrumentalDanielTriunfo::El dolor de la amada perdida ( Instrumental) - Daniel Triunfo.ogg` | Public Domain Mark 1.0 | 206，16 字节 | `application/ogg` | ffmpeg 10s |

## 6. 限制

- 两个来源都以英文/西语等开放音频为主，不是中文流行曲库；
- 许可白名单仅 PDM/CC0，覆盖范围保守；
- 未做 Android 播放器、真实下载落盘、真机或中国大陆网络验收；
- `audio_music` / `opensource_audio` 条目权利链仍依赖上游声明，无法做法律级审查。

## 7. 结论

新增两个完整独立 Provider，均有独立 ID、API、Factory、生产注册、默认启用、自动化测试与真实音频证据；没有空壳、没有重复曲库、没有复用历史脚本或凭据、没有放宽下载许可。
