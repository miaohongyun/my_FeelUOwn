# K6.13 专项 B：统一曲库核心数据模型

> 代码：`core/model/src/commonMain/kotlin/org/feeluown/mobile/CatalogModels.kt`、`SourceCapabilityRegistry.kt`、`QualityEvidence.kt`、`TrackLicense.kt`
> 测试：`CatalogModelsTest.kt`、`QualityEvidenceSamplesTest.kt`

## 1. CanonicalTrack

统一歌曲实体，只描述“这首歌是什么”，不携带任何来源的临时签名播放地址：

| 字段 | 语义 |
|---|---|
| `canonicalTrackId` | 统一曲目 ID（由归一化标题 + 艺术家 + 版本稳定计算） |
| `title` | 展示标题，保留原始名称 |
| `artists` | `ArtistRef` 列表（可带稳定 ID 与角色） |
| `albumId` | 专辑标识或名称 |
| `releaseDate` / `language` | 发行日期与语言 |
| `durationMs` | 时长（毫秒） |
| `version` | `RecordingVersion`（Live/Cover/Remix/Instrumental/Acoustic/Demo/Karaoke/Solo/SpeedChanged/Remaster） |
| `coverUrl` | 封面 |
| `isrc` | ISRC |
| `sourceTrackIds` | 各来源曲目引用 `SourceTrackRef`（含是否完整曲目/是否试听/时长） |
| `recordingIdentity` | 可选录音身份快照 |

## 2. RecordingIdentity 与匹配

- `RecordingIdentity`：ISRC、归一化标题、归一化艺术家集合、专辑、时长、发行日期、版本、音频指纹、置信度、状态、证据列表。
- `RecordingMatchStatus`：`SAME_RECORDING` / `LIKELY_SAME_RECORDING` / `DIFFERENT_RECORDING` / `UNCERTAIN`。
- 匹配规则与阈值见 `k6-13-recording-identity.zh-CN.md`。

## 3. SourceCapabilityDeclaration

每个来源显式声明：`providerId`、`canSearch`、`canProvideMetadata`、`canResolvePlayback`、`canProvideFullTrack`、`canProvideHighQuality`、`canProvideLicenseInfo`、`canDownload`、`requiresLogin`、`requiresMembership`、`supportedPlatforms`、`regionAvailability`、`loginMode`、`healthStatus`。

`SourceCapabilityRegistry` 行为：

- `register(declaration)` 仅更新本进程能力视图，不修改用户 Provider 启用状态；
- `registered(providerId)` 返回显式声明或 `null`；
- `resolve(providerId)` 未注册时返回保守声明（可搜索/元数据，不可播放、不可提供完整曲目、健康未知）。

## 4. QualityEvidence

字段：`codec`、`container`、`bitrateKbps`、`sampleRateHz`、`bitDepth`、`channels`、`durationMs`、`fileSizeBytes`、`sha256`、`masterProvenance`、`transcodeHistory`、`verificationMethod`、`qualityTier`。

档位：`LOSSLESS_VERIFIED`、`LOSSLESS_FORMAT_ONLY`、`HIGH_BITRATE_LOSSY`、`STANDARD_AUDIO`、`UNKNOWN`。`QualityEvidence.classified()` 会按当前字段重新计算档位，不信任外部传入的 `qualityTier`。

## 5. 权利绑定

- `CatalogRightsBinding` 分离播放、缓存、下载权限：`playPermission`、`cachePermission`、`downloadPermission`、`license`、`evidenceSource`、`verifiedAt`。
- `isPlayAllowed` 要求 `playPermission == ALLOWED` 且 `license.playLicense == true`；
- `isDownloadAllowed` 同时要求 `downloadPermission == ALLOWED` 与 `TrackLicense` 的 `downloadLicense`、`personalCopyAllowed`、`platformDownloadAllowed`；
- `catalogRightsFromLicense()` 只做保守映射：未知/缺失许可保持 `UNKNOWN`，绝不自动升级为 `ALLOWED`；
- 实际下载门禁仍为 `evaluateDownloadPermission(track)`（唯一权威），新模型未绕过。

## 6. 搜索/播放候选模型

- `CatalogTrackCandidate`：一条来源候选，含来源、能力、音质、权利、信任层级、官方外链、来源顺序、标题/艺术家匹配分；`isFullTrack = source.isFullTrack && !source.isPreview`。
- `SourceTrustTier`：`LOCAL_USER_SELECTED`、`AUTHORIZED_ONLINE`、`USER_SELECTED_REPLACEMENT`、`OFFICIAL_PARTNER`、`OTHER_AUTHORIZED`、`EXTERNAL_LINK_ONLY`。
- `MergedCatalogTrack`：合并结果，含来源列表、匹配状态/置信度、最佳可播放来源、最佳音质、是否完整曲目、是否可授权播放、官方外链。
- `CatalogSearchResult`：查询、合并曲目、被拒绝来源计数、空状态文案。

## 7. 迁移与兼容策略

- 所有新模型位于 `core:model`，独立于 `MusicTrack`，不改变既有持久化结构；
- `TrackLicense`、`DownloadPermissionStatus`、`LocalTrackMetadata` 仅做向后兼容扩展（序列化注解 / 可空默认值字段）；
- 新模型与旧模型通过 `CatalogTrackAdapter`（`shared` 组合层）和 `LocalLibraryEnhancer` 适配，不强制迁移已有数据；
- 未修改默认 Provider 集合与设置迁移版本。

## 8. 测试覆盖

- `CatalogModelsTest`：`CanonicalTrack` 序列化、未知权利不升级、下载仍受 `TrackLicense` 门禁、测试夹具不进入生产曲库、下架/撤销状态；
- `QualityEvidenceSamplesTest`：20 个音质档位样本与排序；
- `UnifiedCatalogSearchAdapterTest`：既有 `MusicTrack` → 统一候选的适配行为。

## 9. 局限

- `CanonicalTrack.canonicalTrackId` 由归一化文本计算，非全局注册表分配；不同来源仅在合并时生成一致 ID；
- 未引入数据库表或持久化迁移，当前为内存模型与 JSON 序列化样本；
- 未接入真实平台能力声明，实际 Provider 需逐个注册后才能显示为可播放。
