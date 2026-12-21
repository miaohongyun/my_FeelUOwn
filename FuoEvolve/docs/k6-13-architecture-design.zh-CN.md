# K6.13 专项 A：统一曲库架构设计与模块边界

> 阶段：K6.13（中文音乐曲库基础能力建设与官方平台合作攻坚）
> 工作分支：`work/android-community-discovery`
> 基线 HEAD：`a33fef49fa4c07e035cb9a501c0faa04de5f1265`
> master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未修改）

## 1. 目标与范围

K6.13 的工程目标是建立能够承载未来中文音乐曲库的统一基础架构原型：统一曲目模型、录音身份、来源能力声明、音质证据、权利绑定、跨来源搜索合并、统一播放路由、本地曲库增强、原创授权曲库导入工具和官方外链入口。

本阶段**不**修改默认 Provider 集合，不新增空 Provider，不替换现有播放器，不修改 `master`，不接入任何网页逆向播放接口。

## 2. 模块边界与文件布局

| 模块 | 新增内容 | 说明 |
|---|---|---|
| `core:model` | `CatalogModels.kt` | `CanonicalTrack`、`ArtistRef`、`SourceTrackRef`、`RecordingVersion`、`RecordingIdentity`、`SourceCapabilityDeclaration`、`QualityEvidence`、`CatalogRightsBinding`、`CatalogTrackCandidate`、`MergedCatalogTrack`、`CatalogSearchResult` |
| `core:model` | `RecordingIdentity.kt` | 中文文本归一化 `CatalogTextNormalizer` 与 `RecordingIdentityMatcher` |
| `core:model` | `CatalogSearchMerger.kt` | 跨来源合并、分组、排序、可播放判定 |
| `core:model` | `CatalogPresentation.kt` | 普通用户搜索卡片、版本选项、状态文案映射 |
| `core:model` | `QualityEvidence.kt` / `AudioFileQualityParser.kt` | 音质档位分类、头部解析（WAV/FLAC/MP3/ADTS AAC/M4A AAC/ALAC/OGG Vorbis/Opus） |
| `core:model` | `LocalLibraryModels.kt` / `LocalLibraryEnhancement.kt` / `LocalAudioFileInspector.kt` | 本地资产、SHA-256、重复检测、本地-在线匹配、备份恢复、增强适配 |
| `core:model` | `OfficialPlatformLinks.kt` | B 站 / Apple Music / Spotify / YouTube Music 官方外链校验 |
| `core:model` | `AuthorizedCatalogModels.kt` / `AuthorizedCatalogImporter.kt` | 原创授权曲库条目、权利链、导入工具与下架/撤回 |
| `core:model` | `SourceCapabilityRegistry.kt` | 来源能力声明注册表与保守默认声明 |
| `playback:api` | `UnifiedPlaybackRouter.kt` | 播放候选过滤、优先级、有限重试与失败回退 |
| `shared` | `feature/search/UnifiedCatalogSearchAdapter.kt` | 组合层统一搜索服务：既有 `MusicTrack` → 统一候选 → 合并 → 展示状态 |
| `shared` | `feature/search/SearchFeatureBindings.kt` | 新增 `createUnifiedCatalogSearchService(...)` 组合根入口 |

## 3. 架构决策记录（ADR）

### ADR-K6.13-01：统一模型独立于既有 `MusicTrack`

- **决策**：新增 `CatalogTrackCandidate` / `MergedCatalogTrack` / `CanonicalTrack` 等模型，不扩大 `MusicTrack` 字段，不修改 `TrackLicense` / `DownloadPermissionStatus` 语义。
- **原因**：`MusicTrack` 被搜索、播放、下载、本地曲库、持久化大量引用；直接改造回归面过大。适配器 `CatalogTrackAdapter` 负责从既有模型映射。
- **代价**：需要在组合层显式调用适配器；旧调用链不会自动获得统一模型能力（本阶段如实记录）。

### ADR-K6.13-02：来源能力必须显式声明，未注册来源保守不可播放

- **决策**：`SourceCapabilityRegistry` 未注册来源返回保守声明（`canSearch=true`、`canProvideMetadata=true`、`canResolvePlayback=false`、`canProvideFullTrack=false`、`healthStatus=UNKNOWN`）。
- **原因**：不能从“搜索有结果”推断“可以播放完整歌曲”，也不能把未验证来源误判为可播放。
- **影响**：未注册来源的卡片状态为“暂不可播放”；试听来源只在 `canResolvePlayback=true && canProvideFullTrack=false` 时标记 `isPreview`。

### ADR-K6.13-03：统一搜索接入放在 `shared` 组合层

- **决策**：`feature:search` 的 `SearchFeatureOwner<Track, ProviderResults>` 泛型契约保持不变；在 `shared` 新增 `UnifiedCatalogSearchService`，复用现有 `ProviderSearchRepository` 与 `LocalMusicRepository`，输出 `CatalogSearchViewState`。
- **原因**：`feature:search` 不依赖 `core:model`，保持其泛型与既有测试不变可最大限度避免回归；组合层已持有仓库与设置。
- **现状**：服务与测试已完成；现有 Compose 搜索结果页尚未切换到统一卡片（原型阶段），旧搜索链路与全关语义未被修改。

### ADR-K6.13-04：播放路由原型不替换现有播放器

- **决策**：`UnifiedPlaybackRouter` 位于 `playback:api`，以 `PlaybackRouteRequest` / `PlaybackRouteCandidate` 为输入，不直接接管 `FuoPlayerController`、`CrossProviderPlaybackFailover` 或平台播放器。
- **原因**：任务明确禁止重写已有播放器；路由原型先以纯逻辑 + 单元测试验证过滤/优先级/回退语义，后续再通过适配器接入实际播放启动链路。
- **现状**：路由逻辑与 30+30 样本测试完成；尚未接入真实播放执行链，不对外宣称 App 内播放已切换。

### ADR-K6.13-05：音质证据与版权证据分离

- **决策**：`QualityEvidence` 只描述编码/容器/码率/采样率/位深/声道/时长/文件大小/SHA-256/母带来源/转码链/验证方式/档位；版权由 `CatalogRightsBinding` 与 `TrackLicense` 独立表达。
- **规则**：`.flac` 扩展名、容器头、标题“Hi-Res”都不能单独得到 `LOSSLESS_VERIFIED`；必须同时具备无损编码/容器、非声明式验证、已知母带来源且无有损转码链。下载仍以 `evaluateDownloadPermission()` 为唯一门禁。

### ADR-K6.13-06：本地元数据扩展保持序列化兼容

- **决策**：`LocalTrackMetadata` 新增可选字段 `quality`、`sha256`、`fileSizeBytes`，默认均为 `null`；`LocalLibraryBackup` 备份不复制音频文件。
- **原因**：旧本地索引与元数据覆盖文件可继续反序列化，不破坏用户已有数据。
- **现状**：增强模型、映射器与检查器已实现并测试；Android/iOS/Desktop 现有扫描器尚未把音质/SHA-256 写入索引（见 `k6-13-local-library-enhancement.zh-CN.md`）。

## 4. 兼容性保护

- `TrackLicense` 仅新增 `@Serializable` 注解，`evaluateDownloadPermission()` 未改动；
- `DownloadPermissionStatus`、`SongVersionKind` 仅新增 `@Serializable`，枚举值与语义未变；
- 默认 Provider 集合、`CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION`、分享配置、设置迁移均未修改；
- 未改动 `CrossProviderPlaybackFailover`、`ProviderCapability`、`SearchProviderSelection`；
- 用户显式关闭所有音源的语义保持不变。

## 5. 未完成 / 边界

- 统一搜索卡片尚未替换现有 Compose 搜索结果页面；
- `UnifiedPlaybackRouter` 尚未接入实际播放启动链路；
- 本地扫描器未接入音质头解析与 SHA-256 落库（仅提供模型、检查器与适配器）；
- 官方合作材料已准备但未提交；原创授权样板 0 首；
- 未进行真机、模拟器、ADB、设备抓包、中国大陆直连或移动数据测试。
