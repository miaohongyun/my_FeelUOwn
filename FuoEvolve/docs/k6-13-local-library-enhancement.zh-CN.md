# K6.13 专项 F：本地曲库增强

> 代码：`core/model/.../LocalLibraryModels.kt`、`LocalLibraryEnhancement.kt`、`LocalAudioFileInspector.kt`、`AudioFileQualityParser.kt`；`MediaModels.kt`（`LocalTrackMetadata` 可选扩展）
> 测试：`LocalLibraryModelsTest.kt`、`LocalLibraryEnhancementTest.kt`、`AudioFileQualityParserTest.kt`

## 1. 本地音质读取

- 新增 `LocalAudioFileInspector.inspect(bytes, trackId, uri, ...)`：解析音频头（WAV/FLAC/MP3/ADTS AAC/M4A AAC/ALAC/OGG Vorbis/Opus）、计算 SHA-256、生成 `LocalAudioAsset` 与 `QualityEvidence`；
- 纯 Kotlin SHA-256 实现（`LocalAudioFileInspector.sha256Hex`），Android/iOS/Desktop 共用，不依赖平台摘要 API；
- 无法识别格式返回 `null`，不抛异常；
- `LocalLibraryEnhancer.toAudioAsset(track, quality, sha256, fileSizeBytes)` 将既有 `MusicTrack` 与证据组装为本地资产，缺省证据保持 `UNKNOWN`；
- `LocalTrackMetadata` 新增可选字段 `quality`、`sha256`、`fileSizeBytes`（默认 `null`），旧索引/元数据覆盖文件保持反序列化兼容。

## 2. 文件去重

`LocalLibraryDuplicateDetector`：

- `exactDuplicates`：`sha256 + fileSizeBytes` 完全一致 → `EXACT_DUPLICATE`；
- `sameRecordingCandidates`：基于 `RecordingIdentityMatcher` 判定同一录音不同编码/容器 → `SAME_RECORDING_DIFFERENT_FORMAT` 或 `LIKELY_SAME_RECORDING`；
- `analyze` 合并两类结果并去重；
- **所有 `LocalDuplicateGroup.canAutoDelete` 恒为 `false`**，不删除、不移动、不改名任何用户文件；
- 无 SHA-256 的文件不会参与精确重复判定。

## 3. 本地与在线匹配

`LocalOnlineMatcher.findMatches(local, onlineTracks)`：

- 将本地资产转为候选并与合并后的在线曲目比较录音身份；
- 只返回 `SAME_RECORDING` / `LIKELY_SAME_RECORDING`；
- 输出在线曲目 ID、标题、艺术家、匹配状态、置信度、在线可用音质列表；
- `defaultSwitchToOnline` 恒为 `false`——默认不把本地播放切换为在线播放；
- `LocalLibraryEnhancer.analyze(assets, onlineTracks)` 汇总重复组与在线匹配，并显式返回 `autoDeleteEnabled=false`、`autoSwitchToOnlineEnabled=false`。

## 4. 备份与恢复

- `LocalLibraryBackup`：版本、创建时间、播放列表、收藏曲目 ID、元数据覆盖、歌词偏好、本地文件关联信息；
- `copiesAudioFiles` 恒为 `false`，备份不复制用户原始音频文件；
- `LocalLibraryBackupCodec` 提供 JSON 编解码（`ignoreUnknownKeys`、`encodeDefaults`）；
- `LocalLibraryEnhancer.restoreBackup(payload, existingMetadataOverrides, existingLyricPreferences)`：
  - 无效 JSON 或声明 `copiesAudioFiles=true` 的备份返回 `null`；
  - 合并元数据覆盖与歌词偏好时**已有有效值优先**（不覆盖用户当前设置）；
  - 不触碰任何音频文件。

## 5. 与现有本地曲库的关系（如实说明）

- 现有 `LocalMusicRepository` 接口、`LocalMusicFeature`、平台播放器未修改；
- `LocalTrackMetadata` 的扩展字段是可选的，现有 Android/iOS/Desktop 扫描器尚未写入音质/SHA-256；
- 本阶段交付的是增强模型、检查器与适配器，并在 `core:model` 单元测试中验证；**尚未**在 Android MediaStore / iOS / Desktop 扫描流程中实际落库；
- 后续接入点：桌面端 `DesktopLocalMusicRepository.refreshDatabase()` 可在读取 `DesktopAudioMetadata` 后调用 `LocalLibraryEnhancer.inspectTrack`；Android/iOS 需在扫描时读取文件字节或通过平台解码器提供头部信息。接入时必须保持现有索引格式兼容（新增字段可选）。

## 6. 测试覆盖

- `LocalLibraryModelsTest`：精确重复、同录音不同格式、不自动删除、本地在线匹配默认不切换、备份不复制音频文件；
- `LocalLibraryEnhancementTest`：未知音质保持、WAV 检查与 SHA-256、重复分析不自动删除、在线匹配不自动切换、备份往返与已有覆盖优先、非法备份拒绝；
- `AudioFileQualityParserTest`：各格式头部解析与音质档位。

## 7. 局限

- 未接入真实平台扫描器，未在真实音乐库上验证性能与误判率；
- 未实现音频指纹，仅预留字段；
- 未实现备份恢复的 UI 入口；
- M4A 解析只覆盖最小 atom 结构，复杂文件可能无法识别。
