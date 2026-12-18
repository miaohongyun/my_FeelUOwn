# K6.7 播放链路与回退测试报告

日期：2026-12-18
分支：`work/android-community-discovery`
范围：K6.7 新增 4 个默认来源（Internet Archive、Wikimedia Commons、Incompetech、Open Music Archive）+ 仅注册的 Openverse 的搜索 → 重取 → 播放地址链路、失败分类、有限重试、取消传播、来源身份与跨 Provider 回退门禁。

> **边界声明**：本阶段明确禁止真机/模拟器播放测试。本报告全部为 Mock 自动化测试与桌面端真实公开接口取证（Range 206 + ffmpeg 10 秒本机解码），**不是** Android 播放器、模拟器或真机验收。

## 1. 播放链路结构

```
search(keyword)
  └─ Provider 解析独立端点 → MusicTrack(
        id = "{providerId}:{identifier}",
        providerTags = target/coverage/source-identity/license,
        license = TrackLicense(downloadLicense=false, downloadPermissionStatus=UNKNOWN)
     )
resolve(track)
  └─ 播放前重新请求详情/目录/搜索页 → 最新音频 URL + PlaybackPayload(
        url, title, artists, durationMs, source = providerId, headers = UA
     )
跨 Provider 回退（既有 K6.4）
  └─ CrossProviderPlaybackFailover + ProviderHealthTracker
```

设计原则：
- 搜索阶段的音频地址不当作永久地址，播放前必须重取；
- 重取失败返回 `null` 或有限重试后返回 `null`，**不回退到旧地址、不伪造地址**；
- 重取请求与音频 payload 携带明确 `User-Agent`（Commons/IA 默认 Java UA 会被 403）；
- 单个来源失败不吞掉其它来源结果；
- 协程取消（用户停止/切歌）原样传播，不被 Provider 或回退逻辑吞掉。

## 2. 四个新增默认来源的搜索 → 重取 → 播放地址

| 来源 | 搜索 → 曲目键 | 播放前重取 | 重试策略 | 真实 payload 特征 |
|---|---|---|---|---|
| Internet Archive | `advancedsearch.php` → `changqing-internetarchive:{identifier}::{fileName}` | `GET /metadata/{identifier}`，顶层取 `dir` + `d1`/`d2`/`server`，匹配同文件名或首个原始音频 | 最多 2 次尝试、间隔 250ms；503 只重试一次（搜索 1 次 + 重取 2 次 = 3 次元数据调用） | `https://{server}{dir}/{percentEncode(fileName)}`，`.mp3`，`User-Agent: FeelUOwn-K6.7-Chinese-Catalog/1.0` |
| Wikimedia Commons | `generator=categorymembers` + `generator=search` → `tongyi-wikimedia:{pageId}` | `action=query&pageids={pageId}&prop=imageinfo` | 重取失败直接返回 `null`，不做无界重试（失败时仅 1 次请求） | `https://upload.wikimedia.org/...`，`.mp3`，`User-Agent: FeelUOwn-K6.7-Commons-Catalog/1.0` |
| Incompetech | `pieces.json` → `yuningxi-incompetech:{percentEncode(fileName)}` | 重新拉取完整目录并按文件名匹配 | 最多 2 次尝试、间隔 250ms；目录持续失败返回 `null`（搜索 1 次 + 重试 2 次 = 3 次调用），不返回旧地址 | `https://incompetech.com/music/royalty-free/mp3-royaltyfree/{encoded}`，`.mp3` |
| Open Music Archive | `POST search.php`（曲名/艺人两次）→ `fish-music-openmusicarchive:{enc(artist)}|{enc(title)}|{enc(audioPath)}` | 按曲名/艺人重新 POST 搜索并匹配同一 `audioPath` | 最多 2 次尝试、间隔 250ms；第一次两条 POST 都 429 时进入一次有限重试并成功 | `https://www.openmusicarchive.org/audio/{encoded}`，`.mp3`，`User-Agent: FeelUOwn-K6.7-OpenMusicArchive/1.0` |

播放前重取的生产接线验证（`K67CommunitySearchToPlaybackFlowTest`，通过 `createKotlinProviderRepository` / `repo.searchAll` / `repo.resolveTrack` 驱动）：

- **Internet Archive**：搜索得到 `old-guzheng.mp3`；`resolveTrack` 重取后返回 `fresh-guzheng.mp3`，`durationMs=142_000`，`source="changqing-internetarchive"`，payload 携带 UA；曲目 `target:changqing`、`source-identity:internet-archive:...`、`cc:CC0`，`canDownloadTrack=false`。
- **Wikimedia Commons**：搜索得到 `old.mp3`；`resolveTrack` 请求 `pageids=94087451` 后返回 `fresh.mp3`，`durationMs=179_000`，`source="tongyi-wikimedia"`，携带 UA；`Public domain` 曲目仍 `canDownloadTrack=false`。
- **Incompetech**：搜索 `Guzheng City`；`resolveTrack` 重新拉取目录并得到 `Guzheng City (Refreshed)`，`durationMs=115_000`，`artists="Kevin MacLeod"`；`CC BY` 曲目仍 `canDownloadTrack=false`。
- **Open Music Archive**：搜索 `Pinetop's Blues`；`resolveTrack` 重新 POST 搜索并返回 `Pinetop's Blues` 的 `audio/Pinetops_Blues.mp3`，`durationMs=181_000`，携带 UA；`Public domain` 曲目仍 `canDownloadTrack=false`。

## 3. 失败分类与隔离

测试：`provider/community/src/commonTest/kotlin/org/feeluown/mobile/provider/community/K67PlaybackStabilityTest.kt`（11 个用例）与 `shared/src/commonTest/.../K67CommunitySearchToPlaybackFlowTest.kt`（6 个用例）。

| 场景 | 覆盖范围 | 期望与实际结果 |
|---|---|---|
| HTTP 403 / 404 / 429 / 500 | 5 个 K67 Provider（IA、Commons、Incompetech、OMA、Openverse） | 全部归类 `ProviderFailureKind.UpstreamContractChanged`，保留各自 `providerId`，`tracks` 为空，不伪造曲目 |
| DNS / 网络异常 | 同上 5 个 | 归类 `ProviderFailureKind.Network`，保留 `providerId` |
| 请求超时（50ms 超时 vs 500ms 延迟） | IA / Commons / Incompetech / OMA 目录 API | 归类 `CommunityFailure.Network`，不挂起 |
| 播放前重取 503 | Internet Archive | 只重试一次，`metadataCalls == 3`，最终返回新地址 |
| 目录持续 500 | Incompetech | `resolve` 返回 `null`，总调用 3 次（1 次搜索 + 2 次重试），不无限循环、不返回旧地址 |
| 重取 429 | Open Music Archive | 第一次两条 POST 都 429 后，一次有限重试成功，payload 带 UA |
| 重取 500 | Wikimedia Commons | `resolve` 返回 `null`，只发 1 次重取请求，无重试风暴 |
| 非法曲目键 | IA / Commons | 返回 `null`，**不发任何网络请求** |
| 协程取消 | IA 搜索挂起时 `cancelAndJoin` | `job.isCancelled == true`，`CancellationException` 原样传播，不被吞成普通失败 |
| 单 Provider 失败隔离 | 生产 Repository：IA 500 + Incompetech 正常 | 返回 1 条 Incompetech 曲目 + IA 的真实 `failure`，失败不吞掉其它结果 |
| Openverse 429 | 生产 Repository | `tracks` 为空，`failure.providerId="fish-music-openverse"`，`UpstreamContractChanged`，不伪造成功 |

## 4. 来源身份、URL 与许可一致性

`K67PlaybackStabilityTest.resolvedPayloadsKeepHttpsSourceIdentityAndExpectedAudioExtension` 验证：

- 解析出的播放地址均为 `https://` 且以 `.mp3` 结尾；
- `PlaybackPayload.source` 等于各自 Provider ID（`changqing-internetarchive` / `yuningxi-incompetech` / `fish-music-openmusicarchive`）；
- 曲目标签包含对应 `source-identity:`：
  - `source-identity:internet-archive:{identifier}::{fileName}`
  - `source-identity:incompetech:{isrc 或 fileName}`
  - `source-identity:openmusicarchive:{audioPath}`
  - `source-identity:commons:{pageId}`
- 标签不串源：OMA 曲目不包含 `target:changqing`；各 Provider 仅带自己的目标标签（`target:changqing` / `target:tongyi` / `target:yuningxi` / `target:fish-music`）；
- 所有新增来源曲目 `canDownloadTrack() == false`（`downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`）。

## 5. 跨 Provider 回退与健康状态（既有能力复核）

实现：
- `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/CrossProviderPlaybackFailover.kt`
- `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackProviderHealth.kt`
- 测试：`feature/playback/src/commonTest/kotlin/org/feeluown/mobile/CrossProviderPlaybackFailoverTest.kt`（11 个用例，全量 `feature:playback` 共 320 个用例通过）

复核约束：
1. **原曲优先**：`ORIGINAL` 先解析；只有原曲失败才按候选顺序切换；`allowProviderSearch=false` 时不搜索其它来源（尊重“跳过不可用歌曲”设置）。
2. **同曲门禁**：跨来源搜索候选必须通过标题、艺术家、时长与版本匹配，不允许仅凭标题同名切换（`candidateGateUsesTitleArtistDurationNotTitleOnly`）。
3. **健康状态跳过**：`ProviderHealthTracker` 状态为 `HEALTHY` / `DEGRADED` 才可用；`COOLDOWN`（默认失败后 30 秒）与 `UNAVAILABLE`（默认连续 3 次失败后 300 秒）在调度前直接跳过；成功解析重置连续失败计数。
4. **有限候选与去重**：`maxCandidates` 默认 6；重复曲目 id 只解析一次（`SKIPPED_DUPLICATE`）；候选上限阻止无限切换。
5. **失败保留真实尝试链**：全部候选失败时抛 `CrossProviderPlaybackFailure`，携带 `PlaybackFailoverAttempt` 列表（`RESOLVED`/`NO_PAYLOAD`/`EXCEPTION`/`SKIPPED_HEALTH`/`SKIPPED_DUPLICATE`/`SEARCH_FAILED`），不伪造播放地址；搜索失败如实记录 `SEARCH_FAILED`。
6. **取消原样抛出**：回退逻辑捕获 `CancellationException` 后立即重新抛出，不被切换逻辑吞掉。
7. **不泄露敏感信息**：尝试记录只保留 providerId 与结果枚举，不保存原始异常文本或带签名 URL。

与 K6.7 新来源的关系：
- 4 个新增默认来源均已在 `ProviderComposition` 注册并进入默认启用集合，因此可作为 `providerIds` 中的候选来源参与回退；
- 新增来源自身遵循相同的失败分类、有限重试、取消传播与来源身份约束；
- 本轮没有修改回退算法，也没有放宽同曲门禁；新增来源的播放稳定性由 `K67PlaybackStabilityTest` 与 `K67CommunitySearchToPlaybackFlowTest` 单独覆盖。

## 6. 真实音频响应（桌面端，非设备播放）

真实网络验收脚本与 opt-in 测试记录（详见 `docs/k6-7-real-network-report.zh-CN.md`）：

| 来源 | 搜索 | 重取 | Range `0-15` | Content-Type | ffmpeg 10s |
|---|---|---|---|---|---|
| Internet Archive（代理） | HTTP 200 | `/metadata` 顶层解析 | 206 / 16 字节 | `audio/mpeg` | 通过 |
| Wikimedia Commons（代理） | HTTP 200 | 按 `pageid` 重取 | 206 / 16 字节（首次）；复跑上游 429 | `audio/mpeg` | 通过（首次） |
| Incompetech（直连） | HTTP 200，1,443 首 | 重取目录匹配文件名 | 206 / 16 字节 | `application/octet-stream` | 通过 |
| Open Music Archive（直连） | HTTP 200，20 条 | 重新 POST 搜索匹配 `audioPath` | 206 / 16 字节 | `audio/mpeg` | 通过 |

## 7. 未覆盖事项与证据不足

1. **Android 播放器 / 模拟器 / 真机**：未执行（本阶段明确禁止），不把 Range 206 与 ffmpeg 解码冒充播放器验收。
2. **持续播放与切网恢复**：未做长时间播放、网络切换、后台恢复与缓存清理验收。
3. **中国大陆网络**：未做 Wi-Fi/移动数据验收。
4. **Wikimedia Commons 稳定性**：音频节点复跑遇到上游 HTTP 429，存在临时限流；`resolve` 失败返回 `null` 不重试风暴，但真实设备播放可用性仍待最终验收。
5. **Incompetech Content-Type**：响应为 `application/octet-stream`；脚本按允许 octet-stream 的音频处理并解码成功，App 播放器对该类型的处理待最终设备验收确认。
6. **Openverse**：匿名检索空结果且此前 429，未通过验收，仅注册不默认启用；其 429 在 Mock 中如实归为 `UpstreamContractChanged`。
