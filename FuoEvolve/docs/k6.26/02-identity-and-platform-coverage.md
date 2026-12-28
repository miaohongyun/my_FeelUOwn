# K6.26 文档 02：原唱身份门禁与跨平台 ID / 后端覆盖（包 B）

代码提交：`f3afbf3`（`feat(aggregate): close cover identity gaps and expand cross-platform playback coverage`）。

## 1. 原唱身份门禁（`core/model/.../TrackIdentityAnchor.kt`）

- `titleCandidates: Set<String> = emptySet()`（`:39`，默认值兼容旧构造）：`titleScore`（`:165`）取各候选最大值。
- `artistKeys` 为空时统一 `artistScore = NEUTRAL_ARTIST_SCORE = 0.2`（`:65`、`:192`）、`artistMatched = false`，不再按「候选歌手出现在 normalizedTitle」给 0.35/0.15/0.05 且恒 true，避免把未知歌手当原唱匹配加分。
- `fromQuery(query)`（`:217`）纯词法两阶段：
  - 括号分支：`TRAILING_BRACKET_REGEX`（`:207`）匹配尾部「（原唱 XXX）」或 2..20 字且无版本词、不在 `ALIAS_BLACKLIST_REGEX`（`:201`）黑名单 → 拆出歌手锚点，`titleCandidates = setOf(titleKey)`；
  - `splitQueryTokens`（`:349`，空白 / ` - ` / `—` / `–` / 中文两侧 `-` 视作分隔）+ `isNoiseToken`（`:365`，`QUERY_NOISE_WORDS` 含在线播放/完整版/无损/原唱/试听/mp3 等）→ 单 token 时 `artistKeys` 空；多 token 时 `normalizedTitle` 取首 token，`artistKeys` 取各 token + 2~3 词连续 n-gram 的 `artistKeysOf`，翻唱歌手不会与其中任何一段交集。
- `artistKeysOf(artists)`（`:327`）：每片段总加整串规范化 key；尾部括号别名长度 2..20 且不含 `ALIAS_BLACKLIST_REGEX`（翻唱|原唱|伴奏|现场|版|钢琴|纯音乐|live|cover|remix|dj 等）时额外加主名与别名 key。`冯沁苑(买辣椒也用券)` → `{整串, 冯沁苑, 买辣椒也用券}`；`某人(翻唱版)` / `周杰伦 (Live)` 只有整串 key。
- `isBindable` 未改（两者非空必须交集）；`isEnsembleArtist` 未改。

## 2. 跨平台共识自举与增量缓存（`provider/stellarwave/.../StellarWaveProvider.kt`）

- `search(keyword)`（`:125`）：K6.26-D 改为渐进上屏——收集 `searchClient.searchProgressively`，优先平台（QQ/酷狗）任一非空结果首回后再等最多 `FIRST_SCREEN_CATCHUP_MS = 800ms` 追赶窗口即返回已收集 hits，最坏 `SEARCH_COLLECT_MAX_MS = 3_200ms` 兜底；`coroutineScope` 正常结束后统一 `cachePlatformIds(hits)` 落盘，已收集映射不被窗口取消丢失。首屏延迟从 `min(最慢平台, 3200ms)` 降到「首回 + ≤800ms」。
- `bootstrapEffectiveAnchor`（`:418`）：单词查询（如「晴天」）下，仅当 `anchor.artistKeys.isEmpty()`，对标题命中、非 `isCoverAnnotation`、时长 ≥60s 的 hit 按歌手 key 聚合，取跨平台数 `>= MIN_BOOTSTRAP_PLATFORMS(2)` 且平台数/命中数最多者为有效歌手锚点；翻唱不参与自举。
- `rankSearchHits`（`:350`）：`artistMatched = artistConfirmed && 交集非空`；无注记翻唱（歌手与锚点无交集）落 tier2 且 `search()` 给其打 `"翻唱"` tag；带「(原唱 XXX)」注记条目剥离注记后归组并按 `versionTagOf` 标注。
- 增量缓存：`groupPlatformIdsByKey` / `identityToGroupKey` / `groupArtistKeysByKey`（`:90-95`），分组键 = `cleanTitle|versionTag|sortedArtistKeys`（剥离原唱注记、不含专辑名、不含时长），`cachePlatformIds`（`:482`）单链接聚类、`mergeClusterIntoCache`（`:527`）主条目评分；`MAX_PLATFORM_GROUPS = 2_000` 超限裁剪；`cachedPlatformIdsFor`（`:653`）按身份与歌手交集前缀匹配组，返回副本。
- `resolveDetailed`（`:696`）：显式 `platform to songId` 加入 `platformIds` 后并入缓存；缺失平台时若只有酷我/空映射则起播前限时渐进补搜 `enrichmentBudgetFor(totalBudgetMs)`（`minOf(2_500L, 总预算*0.3).coerceAtLeast(600L)`），已有 QQ/酷狗/网易 ID 则 `scheduleBackgroundEnrichment` 后台补全（边收边存，不串行等补搜）；`enrichPlatformIds`（`:765`）多查询词（歌名+歌手、括号别名/主名、纯歌名，≤3）+ 脱敏诊断 `PlatformEnrichmentDiagnostic`。
- `recoverPlatformIds(track, budgetMs)` 与 `lyrics`（`:898`）：自带歌词或缓存 ID 命中直接返回不触发补搜；仅缺失时 ≤`LYRICS_ENRICH_BUDGET_MS(1_200L)` 补搜，独立于歌词请求 `LYRICS_REQUEST_BUDGET_MS(3_000L)` 超时。
- `KotlinProviderRepository.resolveTrackExcluding`（`shared/.../KotlinProviderRepository.kt:202`）：原生网易/QQ 匿名失败时显式传 `startPositionMs = 0L, budgetMs = AGGREGATE_FALLBACK_BUDGET_MS(8_000L)` 调 `fallback.resolveUsingAggregatePool`。

## 3. 解析后端矩阵（`provider/runtime/.../ChineseAggregateBackendPool.kt`）

`UNIFIED_BACKEND_SPECS` 仍 6 个，`licenseStatus` 全部 `AggregateLicenseStatus.ThirdPartyPublicUnverified`（`:135`），A 类官方授权 0 / B 类 0 / C 类 6（版权数不作 GO 门槛）；`gdstudio-wy` priority 90（降权兜底，仍 Enabled）、`xinghai-kg` priority 10（首批稳定参战）、`vkeys-v3-tx` `qualitySupport = setOf("320k")` 如实声明；`resolveBileizhen` 新增 200 JSON `{url}` 兜底，共用 `AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns` 安全校验与质量声明。

**酷我原生后端实测结论（直连低频，未接入）= `KW_BACKEND = NOT_AVAILABLE（附实测请求与返回）`**：
- `search.kuwo.cn/r.s` 搜「晴天 周杰伦」HTTP 200 `MUSICRID=MUSIC_228908`；
- `https://www.kuwo.cn/url?...&rid=MUSIC_228908` → HTTP 404；
- `https://m.kuwo.cn/newh5app/api/mobile/v1/music/src/228908` → HTTP 200 `{"code":404,"success":false,"error":"CSRF Token Not Found!"}`；
- `http://antiserver.kuwo.cn/anti.s?type=convert_url&rid=MUSIC_228908&format=mp3&response=url` → HTTP 200 `text/html` 纯文本 https 直链，`Range: bytes=0-65535` → 206 `Content-Range: bytes 0-65535/181521`（总长 181521 字节与 269s 曲目不符，疑似短片段/低码率且无码率参数）；
- `https://nmobi.kuwo.cn/mobi.s?...&br=320kmp3` → HTTP 200 `{"code":200,"data":{"bitrate":1,"duration":11,...}}`（bitrate/duration 与请求歌曲不符）；`br=128kmp3` 且无 `MUSIC_` 前缀 → `code 4011 parameter error`；
- `https://yy.kxwa.top/lx/api/?types=url&source=kw&id=228908&br=320` 3 次实测：1 次 200/13.5s 成功但降级 128k，2 次 200/13~16.5s `code 500 统一上游请求失败`（不稳定且延迟远超 5s spec 超时）。
因此不写未经验证的假酷我后端；`BACKEND_SUPPORTED_PLATFORMS = {Netease, QQMusic, Kugou}`。

**历史脚本模板上游与长青来源只读评估**：`provider/changqing` 仅 Audius 公开曲库包装（`api.audius.co/v1`，与商业曲库无关）；`feichangdao.js` 模板上游低频实测 `nxinxz`/`chksz`/`oiapi` 均 404、`haitangw` 8.1s 超时 → 不新增第 7/8 后端。

## 4. 身份与缓存测试

- `K626IdentityAnchorTest`（5）：多 token 歌手锚点、多种写法（周杰伦 晴天 / 晴天-周杰伦 / 晴天(周杰伦) / 周杰伦 晴天 原唱）、单词中性分不冒充原唱、括号别名双向匹配、版本词不拆别名。
- `K626StellarWaveIdentityAndCacheTest`（3）：无注记翻唱 Top1 仍原唱且 QQ/酷狗同组、不同平台专辑名不拆组、缓存仅 QQ 时补缺失酷狗与网易 ID 且边收边存。
- `K626BileizhenJsonFallbackTest`（4）：bileizhen 200 JSON `{url}` 兜底 + URL 安全校验。
- `K626AggregateFallbackSourceSwitchTest`（2）：用户关闭主聚合时不兜底、启用时原生网易自带 ID 走池子且不触发关键词补搜。
- `K626StellarWaveProgressiveAndLyricsTest`（2）：优先平台首回后追赶窗口到点即返回不被慢平台拖满、自带歌词直接返回不发起补搜。
