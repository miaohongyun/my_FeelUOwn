# K6.25 包 A：原唱身份锚点、跨平台 ID 门禁与搜索去重

> 基线 `452dc0244afe099c069399dda32aba28e80b2484`，分支 `work/android-community-discovery`。
> 目标：让「首选条目」与后端实际解析所用平台 ID 都指向目标原唱录音，杜绝「拿 `晴天 (原唱 周杰伦)` / RyaVocal 翻唱线路算周杰伦原唱通过」。

## 1. 身份锚点 `TrackIdentityAnchor`

文件：`core/model/src/commonMain/kotlin/org/feeluown/mobile/TrackIdentityAnchor.kt`

- 字段：`normalizedTitle`、`artistKeys: Set<String>`、`expectedDurationMs`、`versionKinds: Set<SongVersionKind>`。
- `fromQuery(query)`：从查询词构造锚点，`artistKeys` 为空（歌手分走查询词包含匹配），`versionKinds = SongVersionMatcher.kindsOf(query)`。
- `fromMetadata(title, album, artists, durationMs)` / `fromTrack(track)`：把标题/专辑的版本标记与歌手名一起纳入锚点。
- `match(title, artists, album, durationMs)` 返回 `AnchorMatchResult(score, isIdentityMatch, isCoverMismatch, reason)`：
  - `isCoverMismatch` 在「候选歌手与锚点歌手无交集」或「标题含他人原唱注记」时置真；
  - `versionConflict = versionKinds != candidateVersions`；
  - `durationConflict` 用 `max(3s, 2%)` 阈值；
  - `isIdentityMatch = titleMatched && artistMatched && !versionConflict && !durationConflict && !isCoverMismatch`；
  - 翻唱匹配分乘 0.5，保证排序劣势但不直接丢弃（供诊断）。
- `isBindable(...)`（跨平台 `platformIds` 门禁）：允许专辑名带 Live 差异（标题与歌手一致时），拒绝四类冲突——① 翻唱注记、② 歌手无交集、③ 硬版本冲突集合 `{COVER, INSTRUMENTAL, KARAOKE}` 双向不等、④ 时长差 > `max(3s, 2%)`。

## 2. `(原唱 XXX)` 识别与剥离

文件：`core/model/src/commonMain/kotlin/org/feeluown/mobile/SongVersionMatch.kt`

- `originalArtistAnnotation(title)`：识别 `…(原唱 XXX)` / `…（原唱 XXX）` 注记，返回被注记的原唱歌手名。
- `stripOriginalArtistAnnotation(title)`：剥离该括号段，得到用于标题规范化比对的干净标题。
- `isCoverAnnotation(title, artist)`：当标题含「原唱 XXX」而实际歌手与该 XXX 不一致时判为翻唱注记；`stripTrailingVersionMarkers` 同时剥离 `(原唱 XXX)` 与常见尾缀版本标记。
- `conflicts(a, b)` 为双向集合不等（用于严格版本冲突判定）；`rank(a, b)` 用于软排序。

结果：`晴天 (原唱 周杰伦)` / `RyaVocal` 被判 `COVER`，其 `platformIds` 不允许绑定到「晴天 / 周杰伦」锚点，也不占默认搜索 Top1。

## 3. 跨平台 `platformIds` 门禁

`StellarWaveProvider.cachePlatformIds(hits)`（`provider/stellarwave/.../StellarWaveProvider.kt:351`）在缓存不同平台 ID 前，逐条用 `TrackIdentityAnchor.isBindable` 校验候选与原唱锚点可绑定；翻唱、歌手无交集、硬版本冲突、时长越界的 ID 一律不进入 `platformIds`。这样后端池不会拿翻唱 ID 去解析「目标原唱」曲目。

## 4. 搜索首选原唱与跨源去重

- **主聚合搜索排序**：`StellarWaveProvider.rankSearchHits`（`:278`）先按「规范化标题 + 歌手」分录音组，组内按 `anchor.match` 打分选代表，再分梯队：
  - Tier 0：非翻唱、歌手匹配、非 Live（查询本身要 Live 除外），且组内至少含一个 6 后端支持平台（网易 / QQ / 酷狗）ID；
  - Tier 1：身份干净但无后端平台 ID（如仅酷我 ID 的同名条目）；
  - Tier 2：翻唱 / 版本冲突 / 歌手不匹配。
  - 同梯队按 `match.score` 降序、平台优先级升序。翻唱与仅酷我 ID 的条目因此不抢占 Top1。
- **跨源逻辑去重与试听隔离**：`shared/src/commonMain/.../feature/search/SearchFeatureBindings.kt` 的 `mergeLogicalSearchTracks` 通过 `LibraryTrackIdentityResolver.ofTrack(track, isPreview = isPreview)` 归并，`isPreview = track.providerTags.contains("preview-only")`；当 `isPreview` 不同或版本/时长冲突时拆组，避免 30s 试听与完整曲误合并。`AppSearchResultOperations.tracks` 把 `results.tracks` 置于 `bestMatches` 之前，`mergeBestMatchHits` 按 `recordingKey` 去重，`searchTrackPriority` 改为「身份纯度 + 后端覆盖度 + 短试听降权」。

## 5. 智能替换禁止把原唱换成翻唱

文件：`feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackSmartReplacementPolicy.kt`

- `isReplacementCompatible(origin, candidate)`（`:451`）与候选打分（`:405`）双重门禁：只要 `SongVersionMatcher.isCoverAnnotation(candidate.title, candidate.artists)` 或 `TrackIdentityAnchor.match(...).isCoverMismatch` 为真，直接判不兼容；同时要求歌手交集、非 Live/版本冲突、时长阈值。
- 即使原唱线路解析失败需要跨源替换，也不会把「晴天 / 周杰伦」替换成「晴天 (原唱 周杰伦) / RyaVocal」。

## 6. 酷我 Kuwo 缺口处理

6 个解析后端（`gdstudio-wy`、`bileizhen-wy`、`xinghai-wy`、`vkeys-v3-tx`、`xunhuisi-qq`、`xinghai-kg`）覆盖网易 / QQ / 酷狗三个平台，**酷我 Kugou 暂无解析后端**（见 `StellarWaveProvider` 中 `BACKEND_SUPPORTED_PLATFORMS` 注释 `:590`）。因此：
- 仅搜到酷我 ID 的同名条目降为 Tier 1，不占 Top1、不喂给只吃网易/QQ/酷狗 ID 的后端；
- 搜索侧仍保留酷我平台 ID 作为展示与跨平台补全线索（`recoverPlatformIds` 会重新检索以获得网易/QQ/酷狗 ID），但绝不把酷我 ID 冒充成某后端平台的线路。

## 7. 必写单测与验证

| 测试类 | 覆盖 |
|---|---|
| `core/model/.../K625IdentityAnchorTest.kt` | `(原唱 周杰伦)` 翻唱判 COVER 且不可绑定周杰伦锚点；原唱注记识别/剥离与正常括号不误判；专辑 Live 差异可绑定而同名异歌手不绑定；锚点评分原唱优于翻唱 |
| `provider/stellarwave/.../K625StellarWaveIdentityAndFallbackTest.kt` | 网易 Top1 为 RyaVocal 翻唱且四平台顺序不同时首选仍为周杰伦原唱 |
| `shared/.../K625SearchMergeBestMatchesTest.kt` | `bestMatches` 跨源逻辑去重、preview-only 与完整曲拆组 |
| `feature/playback/.../CrossProviderPlaybackFailoverTest.kt` | `candidateGateUsesTitleArtistDurationNotTitleOnly` + 新增 `(原唱 XXX)` 注记翻唱不得作为智能替换候选 |

真实网络 30 首主测的身份命中率、Top1/Top3 与后端实际喂入 ID 见 `docs/evidence/k6-25/direct-30x-320k.json` 与 `docs/k6.25/02-scheduler-and-preflight.md`。
