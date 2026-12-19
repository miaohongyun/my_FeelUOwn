# K6.12 专项 F：高音质音频检测与质量评估

## 1. 原则

音质不能由文件名、标题、标签或宣传文案判断。

本项目统一分类：

| 分类 | 含义 |
|---|---|
| `LOSSLESS_VERIFIED` | 实际音频数据证明无损编码，且母带/作者直供来源可核实，无有损转码历史 |
| `LOSSLESS_FORMAT_ONLY` | 容器/编码无损，但母带质量不明 |
| `HIGH_BITRATE_LOSSY` | AAC/MP3/OGG 等有损编码，码率较高 |
| `STANDARD_AUDIO` | 有损编码，码率一般 |
| `UNKNOWN` | 没有足够实测数据 |

禁止：

- 把 AAC 转 FLAC 当无损；
- 把 48kHz/24bit 重采样当母带；
- 把 `flac.display=true` 当无损；
- 把 HTTP 200 或 ffmpeg 解码当授权；
- 把本机解码当 Android/iOS 播放器验收。

## 2. 实测样本

### B 站 DASH

样本：`BV1f9yZz4EKP`，UP 主“8K满血”。

| 档位 | 编码 | 采样率 | 位深 | 码率 | 时长 | 大小 | 分类 |
|---|---|---:|---:|---:|---:|---:|---|
| 30216 | AAC | 48 kHz | 未知 | 65 kbps | 8.256 s | 68,714 B | STANDARD_AUDIO |
| 30232 | AAC | 48 kHz | 未知 | 132 kbps | 8.256 s | 126,406 B | HIGH_BITRATE_LOSSY |
| 30280 | AAC | 48 kHz | 未知 | 223 kbps | 8.256 s | 208,416 B | HIGH_BITRATE_LOSSY |

33 份 `playurl` 证据中只观察到 `30216/30232/30280`，无 `30250/30251`，无 `dash.flac.audio`。

证据：`docs/evidence/k6-11a/audio302*.ffprobe.json`、`audio-quality-summary.json`。

### Audius

样本：《青花瓷》粵語，用户 `annie`，trackId `VPOqQ4P`。

- MP3，48 kHz，立体声，320 kbps；
- 241.186 秒，9,650,266 字节；
- ffmpeg 解码退出码 0；
- 分类：`HIGH_BITRATE_LOSSY`；
- 版权链未核实，疑似用户上传翻唱，不计入授权曲目。

证据：`audius-track-VPOqQ4P.ffprobe.json`、`audius-track-VPOqQ4P-ffmpeg.exit`。

### ccMixter

样本：《LI Bai – A Homesick Night(vocals)》，用户 `moonofmagick`。

- MP3，44.1 kHz，立体声，约 110 kbps；
- 9.872 秒，140,459 字节；
- ffmpeg 解码退出码 0；
- 分类：`STANDARD_AUDIO`；
- 中文诗歌/人声，不是现代中文流行；`systags` 含 `cczero`，仍需回源核实。

另一个 `.flac` 下载仅返回 10 字节 `Forbidden`，不能作为无损证据。

证据：`ccmixter-li-bai.ffprobe.json`、`ccmixter-the-king.flac`。

### Internet Archive / Wikimedia Commons

K6.10 记录：

- IA `nizamdredd-belladonna`：Range 206 + ffmpeg 10 秒通过；
- IA `opensource_audio` CC0/CC BY 样本：Range 206 + ffmpeg、下载落盘闭环；
- Commons `pageid=94087451`：Public domain、Range 206 + ffmpeg 10 秒通过。

本阶段没有重新取得完整 ffprobe 数据，不补造编码、位深或码率，分类保持 `UNKNOWN`。

## 3. 分布

| 分类 | 样本数 |
|---|---:|
| LOSSLESS_VERIFIED | 0 |
| LOSSLESS_FORMAT_ONLY | 0 |
| HIGH_BITRATE_LOSSY | 4 |
| STANDARD_AUDIO | 2 |
| UNKNOWN | 3 |

本阶段未取得任何现代中文流行的无损/Hi-Res 样本。

## 4. 检测流水线建议

1. 取得完整文件或稳定授权 CDN 地址；
2. 记录 SHA-256、MIME、扩展名、长度；
3. ffprobe 读取 codec/sampleRate/bitDepth/bitrate/channels/duration；
4. 记录转码链与母带来源；
5. 有损转码历史直接降级；
6. 绑定 `RightsEvidence` 与 `QualityEvidence`；
7. 在 App 内播放成功后再升级证据等级；
8. 真机、中国大陆网络另行专项验证。

## 5. 判定

高音质不是当前突破口：没有可验证的无损中文流行来源。最值得建设的是“音质证据模型 + 授权原始音源”，而不是继续从视频流提取 AAC。
