# K6.20-G 真实音质与无损证据专项

- 日期：2026-12-23
- 范围：5 个可实际取流上游（`gdstudio-api-php`、`vkeys-api`、`xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`）的实际音频格式、采样率、位深、声道、码率、完整流、解码结果、是否转码/伪装。
- 证据文件：`docs/evidence/k6-20/quality-evidence.json`（200 条批量逐线路声明/估算码率）、`upstream-probe-vkeys-q10.json`（24bit/48kHz FLAC 单样本 + 高频能量对比）、`candidate-probe-extra.json`（`bileizhen.lossless.download` 全流下载与 ffprobe/解码）、`docs/evidence/k6-19/stream-decode-evidence.json`（K6.19 对照样本）。
- 环境：桌面真实网络（经本地代理出网，非中国大陆直连、非 Android 真机）；全流下载文件仅存本机临时目录，不入库。

## 1. 质量证据分级与本次判定门槛

沿用 5 级证据：`DECLARED` → `METADATA_VERIFIED` → `STREAM_VERIFIED` → `DECODE_VERIFIED` → `LOSSLESS_VERIFIED`。

| 级别 | 判定条件 |
|---|---|
| DECLARED | 仅上游接口声明（码率/档位/格式），无独立校验 |
| METADATA_VERIFIED | 声明与元数据自洽（如 `size×8/duration` 与声明码率误差 ≤10%） |
| STREAM_VERIFIED | Range `bytes=0-1023` 真实获取音频字节：HTTP 206/200、音频 Content-Type、字节数 ≥512、非 HTML |
| DECODE_VERIFIED | 完整文件下载后 `ffprobe` 识别容器/编码 + `ffmpeg -f null -` 全流解码返回码 0 |
| LOSSLESS_VERIFIED | 在 DECODE_VERIFIED 基础上同时满足：① 无损容器/编码（FLAC）；② 位深/采样率不低于 CD（16bit/44.1kHz）且为真实原始位深；③ 码率/大小与无损自洽（非上采样/非低码率填充）；④ **频谱证据排除有损转码**（能量延伸到接近奈奎斯特上限，尤其是 24bit/48kHz 样本在 22.05kHz 以上仍有明显能量，320k mp3 或 16/44.1 上采样不可能具备）；⑤ 来源为官方平台 CDN 直链 |

**不降低标准**：只有 `.flac` 扩展名或接口 `br` 字段不构成无损证据；16bit/44.1kHz FLAC 若频谱分布与同曲 320k mp3 基本一致（无法排除由有损转码），只记 `DECODE_VERIFIED`，不升 `LOSSLESS_VERIFIED`。

## 2. 200 条批量结果（逐线路）

- 成功线路 809 条，全部 `STREAM_VERIFIED`；其中完整线路 784 条、疑似试听/片段 25 条（`previewSuspect`，不计入完整播放）。
- 批量内 `DECODE_VERIFIED` = 0、`LOSSLESS_VERIFIED` = 0（未逐条全流下载解码，不把 STREAM_VERIFIED 冒充解码或无损）。

### 2.1 各上游声明质量与实际兑现

| upstreamKey | 声明档位（线路数） | 完整且达标 | 完整但码率低于声明 | 试听/片段 | 说明 |
|---|---|---|---|---|---|
| `gdstudio-api-php` | 320k（110）、128k（1） | 108（avg 320.1k） | 0 | 2 | 1 条 320k 无时长无法估算；128k 为片段 |
| `bileizhen-top` | exhigh 未返回数值（144） | 142（avg 320.1k） | 0 | 2 | 2 条总大小 <2MB 片段（含 1 条约 960KB，对应 VIP 歌曲） |
| `xinghai-kxwa` · wy | 320k（143）、128k（1） | 142（avg 320.0–320.4k） | 0 | 2 | wy 320k 兑现良好 |
| `xinghai-kxwa` · kg | 320k（145） | 103（avg ≈320k） | **30（avg ≈128k）** | **12** | 酷狗线路 29%（42/145）未兑现 320k 声明：30 条完整但约 128k、12 条为 <2MB 片段 |
| `vkeys-api` | 319k（46）、320k（46）、321k（1） | 93（搜索候选无时长，未估算） | 0 | 0 | K6.19 全流解码样本证实为 320k mp3（12,042,645 字节 / 301.0s） |
| `xunhuisi-store` | 标签「320kbps AAC」（166）、「128kbps AAC」（7） | 166（实际约 192k AAC） | 见说明 | 7 | **上游 320k 标签不实**：ffprobe 实测约 192kbps AAC-LC（见 3.5）；7 条 128k 全部为试听/片段 |

### 2.2 试听/片段（previewSuspect）分布

25 条线路涉及 21 首歌曲，但仅 `E1-085 潇洒走一回` 完全依赖片段（其余 20 首均有完整线路）：

| upstreamKey | 条数 | 表现 |
|---|---|---|
| `xinghai-kxwa`（kg） | 13（12 条声明 320k + 1 条声明 128k） | 总大小 <2MB 的短片段（VIP 歌曲回退） |
| `xunhuisi-store` | 7 | 「M4A标准(128kbps AAC)」；E1-085 样本 ffprobe 78.34s / 97,663bps，确认为片段 |
| `bileizhen-top` | 2 | 总大小 <2MB（约 960KB，VIP 歌曲） |
| `gdstudio-api-php` | 2 | 1 条 320k 总大小 1.2–2MB、1 条 128k 960KB |

## 3. 固定样本全流解码与无损验证

### 3.1 gdstudio wy 320k mp3（K6.19 对照样本）

12,087,507 字节，`ffprobe`：mp3 44.1kHz 2ch 320,000bps，时长 302.12s，`ffmpeg` 全流解码 rc=0 → **DECODE_VERIFIED**。

### 3.2 gdstudio wy FLAC（K6.19 对照样本）与 bileizhen wy lossless FLAC（K6.20 复核）

- 两者同为 33,379,113 字节、16bit/44.1kHz、883,864bps、302.12s 的 FLAC，`ffmpeg` 全流解码 rc=0 → **DECODE_VERIFIED**（格式与完整解码已验证）。
- 高频能量（`highpass=f=<Hz>,volumedetect`，mean dB）与同曲 320k mp3 对比：

| 样本 | 16k | 18k | 20k | 21k | 22k |
|---|---|---|---|---|---|
| 320k mp3（gdstudio） | -45.2 | -50.5 | -59.8 | -70.8 | **-91.0** |
| 16bit/44.1k FLAC（bileizhen） | -45.2 | -50.2 | -57.9 | -66.4 | **-91.0** |
| 24bit/48k FLAC（vkeys quality=10） | -44.5 | -48.4 | -53.5 | -56.9 | **-61.6**（23k -69.7） |

- 16/44.1 FLAC 在 22kHz 处截止（CD 奈奎斯特 22.05kHz），高频分布与同曲 320k mp3 基本一致，**无法排除由有损转码**，因此不升级为 `LOSSLESS_VERIFIED`（与 K6.19 判定一致）。

### 3.3 vkeys quality=10 24bit/48kHz FLAC（K6.20 单样本）

- 请求：`https://api.vkeys.cn/music/tencent/song/link?mid=000T1Ws32MWrUj&quality=10`（平凡之路 朴树）。
- 结果：HTTP 200、`code=0`、`kbps=1696kbps`，音频主机 `ws.stream.qqmusic.qq.com`、扩展名 `.flac`。
- Range `bytes=0-1023` → 206，`Content-Range: bytes 0-1023/63971339`，`content-type: audio/x-ogg`。
- 完整下载 63,971,339 字节；`ffprobe`：`codec_name=flac`、`sample_rate=48000`、`channels=2`、`bits_per_raw_sample=24`、`duration=301.000000`、`bit_rate=1700234`；`ffmpeg` 全流解码 rc=0 → **DECODE_VERIFIED**。
- 频谱证据：22kHz 处 mean -61.6 dB / max -28.2 dB，23kHz 处 mean -69.7 dB / max -37.8 dB —— **明显高于 CD 奈奎斯特上限（22.05kHz）仍有真实能量**，不可能是 320k mp3（22kHz 处 -91 dB）或 16/44.1 上采样所得；结合 FLAC 24bit/48kHz 容器与全流解码通过，该单样本判定为 **LOSSLESS_VERIFIED**。
- **可用性限制**：同一歌曲 `quality=9` 返回 `code=110001` 风控；K6.19 与本次多次 quality=8 请求也频繁触发 110001（本批 237 次尝试中 127 次）；quality=10 仅单次低频成功、无法稳定复现，因此只作为技术证据，不进入产品常规高音质来源，也不作为「稳定无损来源」计入验收。

### 3.4 vkeys quality=8 320k mp3（K6.19 对照样本）

12,042,645 字节，mp3 44.1kHz 2ch 320,000bps，301.0s，全流解码 rc=0 → **DECODE_VERIFIED**。

### 3.5 xunhuisi m4a 实测（K6.20 复核）

| 样本 | 上游标签 | 实际 ffprobe | 时长 | 字节 | 结论 |
|---|---|---|---|---|---|
| 平凡之路（E1-001） | M4A高品质(320kbps AAC) | AAC-LC 44.1kHz 2ch，191,831bps（容器 193,336bps） | 301.07s | 7,275,990 | 完整曲目；**标签 320k 不实，实为约 192k AAC**；DECODE_VERIFIED |
| 七里香（E1-005） | M4A高品质(320kbps AAC) | AAC-LC 44.1kHz 2ch，191,353bps（容器 192,860bps） | 299.28s | 7,214,942 | 同上 |
| 潇洒走一回（E1-085） | M4A标准(128kbps AAC) | AAC-LC 44.1kHz 2ch，96,039bps（容器 97,663bps） | 78.34s | 956,416 | **试听/片段**，不计入完整播放 |

→ 应用内 `xunhuisi-qq` 已改为 `qualitySupport=setOf("192k")`、`declaredQuality="192k"`、`declaredBitrateKbps=192`，不再重复上游夸大的 320k 标签（见 `PublicWebBackends.kt` 与 `PublicWebProviderTest`）。

### 3.6 其他格式观察

- `xinghai-kg` 15 条线路返回 `Content-Type: application/octet-stream`，但前 4 字节为 ID3（`49443303`/`49443304`）真实 MP3 数据，按音频流接受；不因 Content-Type 误判。
- 未发现任何上游返回 FLAC 之外的无损编码（ALAC/WAV/APE 等）；未发现 DRM/加密容器。

## 4. 转码/伪装检查结论

1. **声明虚高（有，需纠正）**：
   - xunhuisi 标签「320kbps AAC」实为约 192k AAC-LC（2 个样本 ffprobe 一致）；已改保守声明 192k。
   - xinghai 酷狗线路声明 320k，实际 42/145（29%）为约 128k 完整曲目或 <2MB 片段；网易云线路 320k 兑现良好（142/143）。
   - bileizhen 2 条、gdstudio 2 条为片段（VIP 歌曲回退），按试听隔离。
2. **无损转码**：16/44.1 FLAC（gdstudio/bileizhen）无法排除由有损转码，仅 DECODE_VERIFIED；未发现 24/48 FLAC 由有损转码的迹象（频谱在 22–23kHz 有真实能量）。
3. **试听冒充完整**：已通过「声明码率 <256kbps 或总大小 <2MB」与 ffprobe 时长复核隔离；E1-085 被正确排除。

## 5. 结论（G 必答）

- **是否找到真正可验证的无损中文来源？**
  - **技术上**：找到 1 个达到 `LOSSLESS_VERIFIED` 的单次样本（vkeys `quality=10`，平凡之路，FLAC 24bit/48kHz，63,971,339 字节，全流解码通过，频谱超过 CD 奈奎斯特）。
  - **产品上**：**没有**稳定可用的无损来源。该样本不可稳定复现（同曲 quality=9 风控、vkeys 整体 53.6% 风控），bileizhen 16/44.1 FLAC 仅 `DECODE_VERIFIED` 且无法排除转码；批量 200 条 `LOSSLESS_VERIFIED` 为 0。应用对无证据线路一律按声明/普通音质显示，不宣传无损。
