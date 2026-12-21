# K6.13 专项 D：音质证据模型与本地音频头解析

> 代码：`core/model/.../QualityEvidence.kt`、`AudioFileQualityParser.kt`
> 测试：`QualityEvidenceSamplesTest.kt`（20 个样本）、`AudioFileQualityParserTest.kt`

## 1. 音质证据字段

`QualityEvidence`：`codec`、`container`、`bitrateKbps`、`sampleRateHz`、`bitDepth`、`channels`、`durationMs`、`fileSizeBytes`、`sha256`、`masterProvenance`、`transcodeHistory`、`verificationMethod`、`qualityTier`。

验证方式枚举：`DECLARED`、`CONTAINER_HEADER`、`DECODER_REPORT`、`SPECTRAL_ANALYSIS`、`FINGERPRINT`、`UNKNOWN`。

## 2. 档位判定规则

`classifyQualityTier(evidence)`：

- **无损编码/容器**（FLAC/ALAC/PCM/WAV/APE/DSD 等）：
  - `verificationMethod` 不是 `DECLARED`/`UNKNOWN`，且 `masterProvenance` 为已知来源（非空且非 `unknown` 类占位），且 `transcodeHistory` 中不存在有损转码链（如 `mp3 -> flac`、`aac -> flac`）→ `LOSSLESS_VERIFIED`；
  - 否则 → `LOSSLESS_FORMAT_ONLY`。
- **有损编码**：
  - 码率 ≥ 256 kbps → `HIGH_BITRATE_LOSSY`；
  - 码率 64–255 kbps → `STANDARD_AUDIO`；
  - 码率缺失或 < 64 kbps → `UNKNOWN`。
- 其余 → `UNKNOWN`。

`QualityEvidence.classified()` 重新计算档位；`qualitySortScore` 排序：`LOSSLESS_VERIFIED > LOSSLESS_FORMAT_ONLY > HIGH_BITRATE_LOSSY > STANDARD_AUDIO > UNKNOWN`，同档位按验证方式与参数细分。

## 3. 明确边界

- `.flac` 扩展名、容器头、标题“Hi-Res”**都不能**单独得到 `LOSSLESS_VERIFIED`；
- 只有容器头（`CONTAINER_HEADER`）且无母带来源 → `LOSSLESS_FORMAT_ONLY`；
- 声明式证据（`DECLARED`）即使声称母带来源 → `LOSSLESS_FORMAT_ONLY`；
- 存在有损转码链 → `LOSSLESS_FORMAT_ONLY`；
- 音质证据与版权证据完全分离，音质好不代表有播放/下载授权。

## 4. 本地音频头解析

`AudioFileQualityParser.detect(bytes)` 支持：

| 格式 | 识别内容 |
|---|---|
| WAV (RIFF/WAVE) | PCM codec、声道、采样率、位深、data 大小推算时长 |
| FLAC | STREAMINFO 采样率、声道、位深、总采样数推算时长 |
| MP3 / MPEG Audio | 跳过 ID3v2、帧头版本/码率/采样率/声道 |
| ADTS AAC | profile、采样率、声道 |
| M4A | 遍历 atom 识别 `mp4a`（AAC）或 `alac`（ALAC），读取 mvhd 时长与采样率/位深 |
| OGG | Vorbis / Opus 识别 |

解析失败返回 `null`，不抛异常。解析结果转换为 `QualityEvidence` 时默认 `verificationMethod = CONTAINER_HEADER`，不会自动标记 `LOSSLESS_VERIFIED`（需额外提供 `masterProvenance` 且无转码链）。

## 5. 测试覆盖

- `AudioFileQualityParserTest`：WAV/FLAC/MP3/ADTS/M4A AAC/M4A ALAC/OGG Vorbis/Opus 头部解析、无损证据不足、转码链、码率分类不依赖扩展名、排序；
- `QualityEvidenceSamplesTest`：20 个档位样本（FLAC 容器头/母带/声明式/转码链、ALAC、WAV、MP3 320/256/255、AAC 192/64/63、Vorbis 128/320、Opus 无码率、未知格式、缺容器、未知母带、解码器报告）。

## 6. 局限

- 解析器只读取文件头，不验证完整文件解码与频谱；`LOSSLESS_VERIFIED` 仍依赖来源提供的母带来源证据，不代表音频内容真实性鉴定；
- OGG 码率与时长解析有限，Opus 无码率时保持 `UNKNOWN`；
- M4A 解析基于最小 atom 结构，复杂文件可能无法识别；
- 未接入 Android MediaExtractor/iOS AVFoundation 的真实解码器报告。
