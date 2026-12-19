# K6.12 专项 B：公共音乐数据库与独立来源调查

## 1. 结论

公共开放曲库可以提供真实音频，但**不能解决现代中文流行曲库问题**。

- Internet Archive、Wikimedia Commons、ccMixter、Audius 有真实音频证据。
- 中文命中主要是语言样本、历史录音、器乐、诗歌人声、用户上传翻唱或授权链不明条目。
- 现代中文商业流行在严格权利准入下真实可播放仍为 0。
- Freesound、Smithsonian 等需要本项目自有 API Key，且音效库不能冒充歌曲库。
- 不能继续通过堆砌开放音效/器乐来源来完成“中文曲库”目标。

## 2. 真实查询与音频证据

所有查询通过本机代理 `http://127.0.0.1:7897`，非中国大陆直连。

### Internet Archive

查询 `title:(青花瓷) AND mediatype:audio` 返回 3 条：

- `青花瓷`（creator=11，licenseurl 缺失）
- `青花瓷 - 周杰伦 (R&B Version)`（creator=WARNER MUSIC TAIWAN，licenseurl 缺失）
- `Sứ Thanh Hoa Qing Hua Ci (青花瓷) Sáo Trúc Hoàng Anh Master Of Flute`（器乐）

这些条目不能自动视为授权。K6.10 的 17 条中文真实查询在权利准入后 `rights_admitted=0`、`playable=0`。

证据：`ia-advancedsearch.raw`、`public-sources-research-notes.json`。

### Audius

`/v1/tracks/search?query=青花瓷` 返回 10 条，其中一条为《青花瓷》粵語（用户 `annie`）。

技术验证：

- 完整下载 9,650,266 字节；
- MP3，48 kHz，立体声，320 kbps；
- 时长 241.186 秒；
- ffmpeg 解码退出码 0。

但该曲为用户上传疑似翻唱，版权链未核实，**不计入授权曲目**。

证据：`audius-search.raw`、`audius-track-VPOqQ4P.ffprobe.json`、`audius-track-VPOqQ4P-ffmpeg.exit`。

### ccMixter

`tags=chinese` 返回 5 条，包括《LI Bai – A Homesick Night(vocals)》。

技术验证：

- MP3，44.1 kHz，立体声，约 110 kbps；
- 时长 9.872 秒；
- ffmpeg 解码退出码 0；
- `systags` 含 `cczero`，仍需回源核实。

这是中文诗歌/人声，不是现代中文流行。另一下载 `.flac` 返回 10 字节 `Forbidden`，不能作为无损证据。

证据：`ccmixter-search.raw`、`ccmixter-li-bai.ffprobe.json`、`ccmixter-the-king.flac`。

### Wikimedia Commons

查询显示：

- “周杰伦”多为演唱会图片；
- `filetype:audio 中文` 多为语言样本、语音验证码、地名音频；
- `filetype:audio vocal China` 多为国歌与历史录音。

K6.10 有单个 Public domain 音频样本通过 Range 206 与 ffmpeg 10 秒解码，但不是现代中文流行。

证据：`commons-search-*.json`、`commons-audio-search-*.json`。

### Free Music Archive

`quicksearch=中文` 返回 HTTP 200，但 `data-track-info` 数为 0。K6.6/K6.10 记录中文仅少量田野录音。

证据：`fma-search-chinese.html`。

### Openverse

`q=青花瓷` 返回 403 Cloudflare 页面；K6.10 记录 HTTP 200 但 body 异常、解析曲目 0。不能依赖。

证据：`openverse-audio-query.raw`、`openverse-audio-query.headers`。

### Freesound

匿名请求返回 401 Unauthorized。需要本项目自有 API Key，且主要是音效素材。

证据：`freesound-search-result.json`。

## 3. 来源分级

| 来源 | 中文真实歌曲 | 可播放音频 | 授权清晰度 | 生产价值 |
|---|---|---|---|---|
| Internet Archive | 弱，历史/器乐/权利隔离 | 有 | 需逐曲两层依据 | 补充 |
| Wikimedia Commons | 弱，语言样本/历史 | 有 | 逐文件许可 | 补充 |
| FMA | 很弱 | 有 | 逐曲页核实 | 补充 |
| Jamendo | 本阶段无凭据 | 未验证 | 需应用/许可 | 待申请 |
| Audius | 有用户上传中文/粤语 | 有 | 版权链不明 | 不作生产 |
| SoundCloud | 未验证 | 未验证 | 需凭据 | 待申请 |
| Bandcamp | 作者合作线索 | 未验证 | 购买≠分发授权 | 合作入口 |
| ccMixter | 诗歌/人声，非流行 | 有 | 需回源 | 补充 |
| OpenGameArt | 无 | 有 | 逐作品 CC | 不作中文曲库 |
| OpenMusicArchive | 无中文 | 有 | 逐条核实 | 补充 |
| Musopen | 无中文 | 未验证 | 需核实 | 不作中文曲库 |
| Freesound | 音效 | 401 | 需 Key | 不投入 |
| Openverse | 不稳定 | 未取得 | 聚合需回源 | 不依赖 |

## 4. 判定

公共来源不能成为核心中文曲库。后续应重点转向：

1. 官方平台合作；
2. 原创作者授权曲库；
3. 统一曲库和本地曲库能力建设。

不应继续用音效、器乐、历史录音或翻唱填充现代中文流行曲库。
