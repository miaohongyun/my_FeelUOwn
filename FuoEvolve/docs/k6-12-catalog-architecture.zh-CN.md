# K6.12 专项 E：统一曲库与 Provider 架构设计

## 1. 原则

本阶段只做设计与差距分析，不修改生产代码，不改变默认 Provider 配置。

普通用户默认看到的是统一搜索结果与播放结果，不需要理解 Provider。Provider 管理保留为高级功能。

## 2. 现有架构

已存在的关键模型与能力：

| 模块 | 当前能力 |
|---|---|
| `MusicTrack` | 曲目 ID、标题、艺术家、专辑、source/sourceType、封面、时长、本地 URI、歌词、providerId、providerTags、license、智能替换字段 |
| `ProviderInfo` | providerId、providerName、登录配置、登录模式 |
| `ProviderCapabilities` | 仅描述歌单/收藏等变更能力 |
| `PlaybackPayload` | 播放 URL、标题、艺术家、专辑、headers、qualityProfile、受控解析标记 |
| `AudioQualityProfile` | tier、codec、container、bitrate、sampleRate、bitDepth、channels、isLossless、evidence |
| `CrossProviderPlaybackFailover` | 原曲优先、用户替换、跨来源搜索候选、健康状态过滤、候选上限 |
| `SearchProviderSelection` | 用户启用/顺序、显式全关不回退、零可播放来源降权 |
| `LocalMusicRepository` | Android/iOS/Desktop 实现、目录扫描、封面/歌词、元数据覆盖、本地播放 |

## 3. 主要差距

1. `MusicTrack.id` 不是跨来源统一曲目身份，缺少 canonicalTrackId。
2. 缺少 ISRC、发行时间、语言、版本、统一艺术家/专辑实体与来源 ID 映射。
3. `ProviderCapabilities` 无法声明搜索、元数据、解析、完整曲目、高音质、下载、授权、地域、登录、健康状态。
4. 跨来源合并主要依赖标题相似度与替换策略，缺少录音级指纹与多方元数据仲裁。
5. 音质 tier 可由码率推断，但没有绑定转码链、母带来源与权利证据。
6. 播放回退尚未统一按授权状态、来源能力、地域与登录状态过滤。
7. 本地曲库与在线曲库尚未做统一重复检测和匹配。
8. Provider 概念仍可能在普通用户路径中过早暴露。

## 4. 目标模型

### 4.1 CanonicalTrack

```text
canonicalTrackId
title
artists[]
albumId
releaseDate
language
version            // studio / live / cover / instrumental / remaster
coverUrl
durationMs
lyricsRef
isrc
sourceTrackIds[]   // providerId + externalId 映射
```

### 4.2 SourceCapabilityDeclaration

每个来源独立声明：

```text
providerId
canSearch
canProvideMetadata
canResolvePlayback
canProvideFullTrack
canProvideHighQuality
canProvideLicenseInfo
canDownload
requiresLogin
requiresMembership
regionAvailability
loginMode
healthStatus
maintenanceCost
```

### 4.3 RecordingIdentity

判定“同一录音”必须综合：

- ISRC（可获得时）；
- 标题/艺术家/专辑归一化；
- 时长容差；
- 音频指纹或频谱指纹；
- 版本标记；
- 来源优先级与权利人信息。

禁止仅凭标题相同合并。

### 4.4 QualityEvidence

与 `RightsEvidence` 分离：

```text
codec / container / bitrate / sampleRate / bitDepth / channels
duration / fileSize / sha256
evidence: ProviderDeclared | ContainerVerified | SpectralVerified | PlaybackEngine
transcodeChain
masterProvenance
qualityTier
```

### 4.5 UnifiedPlaybackRouter

顺序建议：

1. 本地文件；
2. 已授权且权利状态通过的音源；
3. 用户明确选择的替换；
4. 官方合作音源；
5. 官方外链跳转入口；
6. 健康状态正常、能力符合的来源；
7. 质量优先级；
8. 失败回退与候选上限。

## 5. 搜索结果体验

- 默认搜索展示统一曲目卡片。
- 同一录音的不同来源折叠为版本选择，不堆叠重复项。
- 无授权结果显示“可查看来源/官方播放”，不显示播放按钮。
- 30 秒试听必须明确标注，不混入完整曲目。
- 用户主动关闭全部音源时保持空状态，不回退默认集。

## 6. K6.13 建议开发顺序

1. `CanonicalTrack` / `SourceCapabilityDeclaration` / `QualityEvidence` 模型原型。
2. 搜索结果合并与版本折叠原型。
3. 播放路由按授权、能力、健康状态过滤。
4. 本地曲库音质、元数据与去重增强。
5. 授权曲库导入工具（先支持 3–5 首样板曲目）。
6. 官方跳转入口（B 站、Apple Music、Spotify、YouTube）。

不建议 K6.13 新增任何需要 Cookie、会员、逆向接口或未经授权音流的 Provider。
