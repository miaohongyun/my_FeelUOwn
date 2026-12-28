# K6.27 文档 02：原唱身份去撞车、追赶窗口与缓存防污染（包 B）

## 1. 歌名撞歌手字段与有效歌手集合（修 G03-1）

`TrackIdentityAnchor.kt` 新增两个可复用 helper，消除「歌名 token 混进 `artistKeys`」导致的假原唱通行证：

```
effectiveArtistKeysOf(title, artists) = artistKeysOf(artists) - { normalizeTitle(title) }
effectiveArtistIntersection(hitTitle, hitArtist) = anchor.artistKeys ∩ effectiveArtistKeysOf(hitTitle, hitArtist)
```

- `match()`：`artistMatched` 改用 `effectiveArtistIntersection`，`coverByArtist` 基于有效交集为空判定；删除旧「候选歌手为空时给 0.05 中性匹配分」分支，杜绝「歌手=歌名」或「陌生主名沾边即过」。
- `isBindable()`：使用 `effectiveArtistKeysOf` 判定有效歌手交集。
- 案例 `告白气球 周杰伦` 遇 `(title=告白气球, artist=告白气球)`：有效歌手集合为空 → `coverByArtist=true`、`isCoverMismatch=true`、`artistMatched=false` → 落 tier 2 并打「翻唱」标签；周杰伦原唱有效交集 `{周杰伦}` 非空 → tier 0。
- 词序对称：`周杰伦 晴天` 与 `晴天 周杰伦` 对 `晴天/周杰伦` 均得有效交集 `{周杰伦}`，不因减去 `normalizedTitle` 误删歌手。

## 2. 合辑 / 直播剪辑 / 多陌生主名串防护（修 G04 元数据层）

新增 `TrackIdentityAnchor.isCompilationOrMultiArtistEntry(title, artists, anchorArtistKeys)`：

1. 命中特征词 `直播|弹唱直播|串烧|合辑|合集|每晚\d+点|翻自|cover[:：]`（忽略大小写）即判合辑；
2. `ARTIST_SPLIT_REGEX` 已含英文分号 `;`，按 `[、/\,，&；; feat/ft/featuring]` 拆出独立片段数 ≥2 且存在片段主 key 不在锚点有效歌手交集时判合辑（陌生主名排第一 + 原唱名挂后）；
3. 豁免：`isEnsembleArtist`（群星/合唱）或 `feat./ft./featuring` 明确标注且主歌手片段在锚点内的真合唱。

`match()` 与 `isBindable()` 均接入该判定；`rankSearchHits()` 与 `search()` 的标签生成复用同一生产 helper，避免 App 与证据 runner 双标。`冯沁苑(买辣椒也用券)` 括号别名（单片段）不受影响。

## 3. 追赶窗口语义重写（修 G03-2）

`StellarWaveProvider.search()` 将 `while (collector.isActive)` 改为「窗口截止时间」为唯一退出条件：

```
stopAt = priorityFirstReturnedAt.isCompleted ? (t0 + 800ms) : (startedAt + 3200ms)
while (true) {
    remaining = stopAt - clock()
    if (remaining <= 0) break
    if (collector.isCompleted) break   // 收齐所有平台才提前结束
    delay(minOf(remaining, 50L))
}
collector.cancel()
```

- 关键修复：绝不以 `collector.isActive` 为循环条件提前放弃尚未返回的慢平台；`channelFlow` 在所有子协程完成时立即关闭，旧写法在部分平台快速完成/失败时会提前退出使 800ms 窗口形同虚设。
- 新增构造参数 `progressiveSearchOverride` 与 `clock`（均带默认值、放在末位，生产签名兼容），仅供虚拟时钟时序测试注入可控渐进流。

## 4. Top1 干净度硬保障（修 G03-3）

`rankSearchHits()` 复用 `effectiveArtistIntersection` + `isCompilationOrMultiArtistEntry`，保证 tier 2 翻唱/合辑排在所有 tier 0/1 之后；`search()` 新增 `rescueOriginalCandidates`：当 Top1 为翻唱/合辑时，用剩余预算（≤1200ms）以「干净标题 + 目标歌手」做一次限时原唱定向补搜，仅并入通过 `isBindable` 的干净候选后重排。全部都是翻唱时仍保留尾部候选供用户手动选择并保留「翻唱/合辑」标签，不伪造 tier 0。

## 5. 缓存聚类与覆盖防污染（修 G04 缓存层）

`cachePlatformIds` / `mergeClusterIntoCache` / `cachedPlatformIdsFor` 三处加固：

- 聚类计算移入 `platformIdsCacheMutex.withLock`，每个 `cleanTitle|versionTag` 桶的核心歌手集合 = 缓存中已有干净原唱组的歌手 key ∪ 本批「单片段歌手」条目贡献的 key；合辑/多陌生主名串条目一律不进入原唱聚类，不与原唱组共享 `groupKey`、不写入原唱组 `mapping`。这解决了跨批写入时 `Jxbb;孙燕姿` 在无本批干净锚点时自证清白的漏洞。
- `mergeClusterIntoCache` 过滤合辑条目，`primary` 必须干净；`groupArtistKeysByKey` 只存干净主歌手 key，不写合辑异主名并集。
- `cachedPlatformIdsFor` 兜底匹配要求有效歌手交集非空、组键不含合辑异主名标记。

## 6. 包 B 测试证据

- `core/model/.../K627TrackIdentityAnchorTest`（6 项）：`告白气球/告白气球` 撞车判翻唱、词序对称、英文分号拆分、`Jxbb;刘若英`/`船长—每晚8点弹唱直播,孙燕姿`/`吃一颗糖,房东的猫` 全判合辑且 `isBindable=false`、干净原唱与括号别名不误伤、feat 真合唱豁免。
- `provider/stellarwave/.../K627IdentityAndCacheAntiPoisonTest`（7 项）：B5_1 撞车落 tier2、B5_2 词序对称、B5_3 合辑直播串打标签、B5_4 **先写干净孙燕姿《遇见》三平台再写合辑条目，原唱 QQ/网易 songId 不被覆盖**（真实执行通过）、B5_5 虚拟时钟验证 700ms 酷狗原唱在 ~900ms 窗口内收下进 Top1、B5_6 虚拟时钟验证全平台同刻完成 ≤200ms 快速返回不空等 800ms、B5_7 仅翻唱候选不伪造 tier0。

门禁：`:core:model:desktopTest` + `:provider:stellarwave:desktopTest` 合计 177 用例 0 失败/错误/跳过，`ciArchitectureCheck` PASS。

> 勘误：包 A 文档 `01` 第 4 节与 commit `a98dd1d` 文案写「`K627PreflightDurationGateTest` 9 项」，实际新增 8 个 `@Test`（provider:runtime desktopTest 从 85 → 93），本包一并更正文档口径。
