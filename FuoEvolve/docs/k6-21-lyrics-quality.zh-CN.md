# K6.21-G 歌词质量专项审计

- 日期：2026-12-23；分支 `work/android-community-discovery`；基线 HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）。
- 方法：只读代码与测试审计；结构化证据 `docs/evidence/k6-21/lyrics-quality-audit.json`。
- **总判定：歌词解析/渲染与人工关联机制较完整（PARTIAL）；来源覆盖严重受限；身份匹配无版本/专辑/时长评分；真机与真实歌词网络获取 NOT_RUN。**

## G1 歌词身份匹配

**代码事实**：
- 播放时歌词来源优先级：`PlaybackLyricsController.kt:170-295` `maybeLoad()` 依次为「用户人工关联（持久化 `associationForTrackId`）→ `currentLyrics()` → `logicalTrack.lyrics`（内嵌/本地 `.lrc`）→ `repository.lyrics(lyricTrack)`」。
- `KotlinProviderRepository.kt:204-211` `lyrics()` 只按 `track.source`/`providerId` 前缀定位 Provider；`ProviderSupport.kt:348` 默认返回 `null`。
- 人工关联搜索：`PlaybackLyricsController.kt:337-353,451-477` 仅生成标题关键词（`lyricsSearchKeyword()` 或 `track.title`，B 站去掉「发现《…》」包装 `:482-499`），结果只做 `it.id != sourceTrack.id` 与 `distinctBy { it.id }`，**不打分、不排序、不按歌手/专辑/时长/版本过滤**，UI 按搜索返回顺序展示。
- 项目已有能力但未接入歌词：`core/model/.../SongVersionMatch.kt:13-80` 识别 11 类 `SongVersionKind`（LIVE/COVER/REMIX/INSTRUMENTAL/ACOUSTIC/DEMO/KARAOKE/…）并支持版本冲突判定与排序；`RecordingIdentityMatcher` 用于统一曲库身份与本地在线匹配（`LocalLibraryEnhancement.kt:121-149`）。**二者均未被 `PlaybackLyricsController` 使用于歌词候选匹配或排序。**

**测试覆盖**：`PlaybackLyricsControllerTest` 13（人工关联优先、关联不可用回落、B 站关键词、对齐偏移、并发请求串号保护等）；`PlaybackLyricsReplacementAlignmentTest` 3；`PlaybackManualReplacementLyricsTest` 2。全部 Fake 仓储 Mock，无真实搜索与版本区分测试。

**真实缺口**：无基于歌名+歌手+专辑+时长+版本的歌词候选评分与冲突过滤；用户可能把 Live/翻唱/Remix/伴奏版本的歌词关联到原版曲目，且系统不提示版本冲突；不同来源同曲的歌词身份无法自动归并（仅用户手工记忆关联，键为 `sourceTrackId`）。

## G2 `PlaybackLyricsController.kt` 歌词来源限制审计

| 审计问题 | 代码事实 | 结论 |
|---|---|---|
| 不同 Provider 歌曲是否都能获得歌词 | 原生 `lyrics()` 仅 3 处实现：`NeteaseProvider.kt:191`、`QQMusicProvider.kt:946`（`QQMusicCompositeProvider.kt:63` 代理）、`YtMusicContentProvider.kt:74`；其余全部继承 `ProviderSupport.kt:348 -> null`，含 K6.20 `publicweb-aggregate` 与所有社区/公有领域 Provider；`BilibiliProvider.kt:99` 仅提供 `lyricsSearchKeyword` | **否**。仅 3 个商业/海外来源有原生歌词；本地文件与下载 `.lrc` 走 `track.lyrics`（`AndroidLocalMusicRepository.kt:357-400`、`AndroidDownloadRepository.kt:502-515`） |
| 人工关联搜索覆盖哪些来源 | `PlaybackLyricsController.kt:10` 硬编码 `LYRICS_ASSOCIATION_PROVIDER_IDS = setOf("netease", "qqmusic", "ytmusic")`，`:30-53` 再从 `registryRepository.providers()`（只含**已启用**来源，`KotlinProviderRepository.kt:106-109`）取交集 | **仅白名单 3 个且需启用**；若三者全关或全失败，抛出首个错误 / 返回空，无其它来源回退 |
| 歌词来源关闭后是否影响已有歌词 | `maybeLoad()` 的 `currentLyrics()`、`logicalTrack.lyrics`、持久化人工关联路径均**不检查 Provider 启用开关**；`KotlinProviderRepository.lyrics()` 使用全量 `providerMap`（未按 `enabledProviderIds` 过滤）。但 `ProviderPlaybackLyricsRepository.search()` 按启用集合过滤 | **不影响已展示/已内嵌/已关联歌词**；仅关闭 netease/qqmusic/ytmusic 后无法再用自动关联搜索获取新歌词 |
| 搜索失败是否合理回退 | `:471-475` 搜索失败只更新 `message` 并保留已有关联；`:224-263` 人工关联不可用则回落到 `logicalTrack.lyrics` 或 `repository.lyrics(lyricTrack)` 并显示 `isLyricsUnavailable=true`；`:283-294` 原生 `lyrics()` 失败显示「暂无歌词」+「搜索并关联歌词」按钮（`LyricsUi.kt:147-160`） | **合理但保守**：无跨来源自动回退（受白名单限制） |
| 用户人工关联是否被自动搜索覆盖 | `maybeLoad()` 先读 `associationForTrackId(lyricTrack.id)` 并走关联分支；`mergedLyrics()` `:156-163` 对 `isManualAssociation` 优先保留已有关联歌词；`:410-414` `selectAssociation` 写入并立即生效；`PlaybackLyricsControllerTest` 有专门用例 `activeManualAssociationKeepsAssociatedLyricsOverEngineLyrics`、`rememberedAssociationIsPreservedWhenLookupFails` | **否**，人工关联优先且跨重启持久化，不被自动搜索覆盖 |
| 是否有合规新歌词来源 | K6.20 新增 `publicweb-aggregate` 仅提供播放流；`provider/publicweb`、`provider/community` 中无任何 `lyrics()` 覆盖；未引入独立开放歌词库（如 LRCLIB 等） | **无**；未新增合规歌词来源 |

## G3 RichLyrics 与 UI 一致性

**代码事实**：
- `core/model/.../RichLyrics.kt:16-94` `composeRichLyrics(main, translation, romanization, annotation)`：剥离 YRC JSON 元信息行（`:122-138`，避免纯音乐显示原始 JSON）；翻译/注释经时间轴对齐（`:162-232` 动态规划，容差 350ms/索引容错 1500ms，过滤制作人员名单行）后以 `__FUO_LYRIC_TRANSLATION__` 分隔符拼接；罗马音以 `__FUO_LYRIC_ROMANIZATION__` 独立轨道拼接。仅在 `NeteaseProvider.kt:835` 与 `QQMusicProvider.kt:970` 调用。
- `shared/.../LyricsParsing.kt`：`parseLyrics()` `:70-83` 拆分三轨道；`parseYrc()` `:247-273` 解析网易 YRC 逐字时间（`LyricWord(startMs, durationMs, text)`）；`parseLrc()` `:275-316` 解析 LRC 时间戳、同时间双行视为原文+译文、过滤 `[ar:]` 等元数据；`currentLyricIndex()` `:332-338`、`karaokeFillProgress()` `:340-365` 提供滚动定位与逐字进度。
- `shared/.../LyricsUi.kt:61-294` `LyricsPanel`：按罗马音（支持 `romanizationWords` 卡拉 OK）→ 原文（YRC `words` 卡拉 OK）→ 译文顺序渲染；`currentLyricIndex` 驱动自动居中滚动；提供「更换歌词」与「微调歌词对齐（-3000..+3000ms）」；`lines.isEmpty()` 显示「暂无歌词」，不伪造歌词行。
- `shared/.../TimedLineLyrics.kt:25-126` `toTimedLineLrc` / `toPlatformTimedLyrics`：输出行级 LRC、逐字增强时间轴（仅 `hasWordTiming` 时生成 `rawLyric`，否则 `null`）、独立 `translationLyric`；消费点 `AndroidNativeAudioEngine.kt:536`、`FuoPlaybackService.kt:117,398,624`、`BluetoothLyricsPublisher.kt:119,355`、`StatusBarLyrics.kt:34`、`ColorOsLiveLyrics.kt`、`LyriconLyricsPublisher.kt`、`BydInstrumentLyricsPublisher.kt`。
- **手机与电视一致性（基线 HEAD 05a57546 事实）**：移动端与电视端共用同一 Compose 源码 `shared/src/commonMain/.../RuntimeFullPlayer.kt:183,268` → `LyricsPanel`（`AppGlobalOverlays.kt:46` 唯一入口），无 TV 专有分支；`feature/cast` 基线仅做 DLNA 音频投屏，无电视歌词轨道/同步协议；`desktopApp` 无歌词面板。蓝牙/车机/状态栏歌词走同一 `parseLyrics`/`toPlatformTimedLyrics`。电视歌词接收端方案属 K6.21 其他任务的新增原型，不在本基线审计范围内，真机电视兼容性亦 NOT_RUN。

**测试覆盖**：`LyricsParserTest` 10、`RichLyricsTest` 7、`TimedLineLyricsTest` 8、`BluetoothLyricsSettingsTest`、`StatusBarLyricsTest`、`InstrumentLyricsWindowTest`、`BluetoothLyricsPublisherTest`（androidApp JVM）、`PlaybackLyricsControllerTest` 13 等；均为纯函数/JVM 单测。

**真实缺口与纪律核查**：
1. **不伪造数据**：无翻译/罗马音/逐字数据时 `translation`/`romanization`/`words` 保持 `null`，`toPlatformTimedLyrics` 的 `rawLyric` 为 `null`，UI 仅渲染真实存在的行；未发现合成或占位歌词。
2. **数据覆盖受限**：RichLyrics 仅网易云/QQ 音乐两源调用；K6.20 新增中文来源、所有社区/本地来源无翻译/罗马音/逐字歌词数据（本地 `.lrc` 仅有单轨时，双行同时间会被 `parseLrc` 推断为译文，属格式约定而非伪造）。
3. `LyricsParsing.kt:301-306` 对同一时间戳两行自动判定「原文+译文」，若自定义 `.lrc` 该时间戳含两条非翻译文本会误合并；无版本/语言字段佐证。
4. 无真机滚动流畅度、电视大屏布局、蓝牙歌词同步显示、真实 Provider 歌词抓取的仪器/端到端验证（NOT_RUN）。

## 4. 结论与解除条件

- **结论**：歌词「渲染与解析」工程较扎实，人工关联保护与不伪造原则成立；但「歌词来源」仍锁定在 netease/qqmusic/ytmusic 三家且关联搜索白名单仅此三家，K6.20 新增可播中文来源基本无歌词；「身份匹配」缺少歌名/歌手/专辑/时长/版本联合评分，存在错配风险。
- **解除条件**：① 引入合规开放歌词来源并接入非白名单 Provider；② 在歌词关联候选中使用 `SongVersionMatcher` + `RecordingIdentityMatcher` 做版本冲突过滤与多维评分；③ 补真机歌词获取/滚动/电视大屏/蓝牙歌词端到端测试。
