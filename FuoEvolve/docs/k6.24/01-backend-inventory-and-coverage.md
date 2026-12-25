# K6.24-01 统一中文后端池清单与覆盖结论

## 一、统一后端池（`provider/runtime/.../aggregate/ChineseAggregateBackendPool.kt`）

主中文聚合源 `stellarwave-aggregate` 由单一宿主承载 6 个后端；所有后端 `credentialRequirement = None`、`licenseStatus = ThirdPartyPublicUnverified`、`disposition = Enabled`、`transport = https`、`timeout = 8s`，不含任何第三方脚本内嵌秘密字面值。

| backendId | upstreamKey | platform | supportedPlatforms | priority | qualitySupport | endpointHost | 解析入口 |
|---|---|---|---|---|---|---|---|
| `gdstudio-wy` | `gdstudio-api-php` | Netease | {Netease} | 10 | 128k/320k/flac | `music-api.gdstudio.xyz` | `api.php?types=url&source=netease&id=<网易ID>&br=320` |
| `vkeys-v3-tx` | `vkeys-api` | QQMusic | {QQMusic} | 10 | 320k | `api.vkeys.cn` | `/music/tencent/song/link?mid=<QQ mid>&quality=8` |
| `xunhuisi-qq` | `xunhuisi-store` | QQMusic | {QQMusic} | 20 | 192k | `api.xunhuisi.store` | `/API/QQMusic/Song.php?mid=<QQ mid>&type=json`（AAC-LC m4a，非试听） |
| `bileizhen-wy` | `bileizhen-top` | Netease | {Netease} | 30 | 128k/320k/flac | `api.bileizhen.top` | `/api/netease?id=<网易ID>&level=exhigh`，302 跳转后白名单升级 HTTPS |
| `xinghai-wy` | `xinghai-kxwa-wy` | Netease | {Netease} | 40 | 128k/320k/flac | `yy.kxwa.top` | `/lx/api/?types=url&source=netease&id=<网易ID>&br=320` |
| `xinghai-kg` | `xinghai-kxwa-kg` | Kugou | {Kugou} | 40 | 320k | `yy.kxwa.top` | `/lx/api/?types=url&source=kugou&id=<酷狗ID>&br=320` |

- `upstreamKey` 去重：同一底层接口只保留一份，避免同轮重复打上游；星海双入口分属网易/酷狗，使用不同 `upstreamKey` 以免互相去重锁死。
- 调度器：`provider/runtime/.../aggregate/AggregateScheduler.kt`（并发竞速、429 冷却尊重 `Retry-After`、half-open、用户关闭永不复活、tail 顺序回退、`disabledBackendIds` 排除）；`AggregatePlatformSearch.kt` 搜索超时 5_500ms；`AggregateUrlPolicy.kt` 出站 API HTTPS + host 白名单 + 解析后私网 IP 拦截 + 5 跳重定向链校验 + URL 脱敏。
- 流预检：`provider/runtime/.../aggregate/StreamPreflight.kt` 的 `KtorStreamPreflightProbe`（Range `bytes=0-4095`、最多读 8KB 即关闭、3500ms 超时、magic bytes 容器识别、200 用 `Content-Length >= 32768`、206 用 `Content-Range` 总长 >=32768、最多 5 跳安全重定向、只带清洗后的 `Referer`/`User-Agent`）。通过预检是竞速胜出条件，失败自动切下一后端。

## 二、跨平台 `platformIds` 解析与缓存

- `StellarWaveProvider.search()` 调用 `cachePlatformIds(hits)`，按 `LibraryTrackIdentityResolver.recordingKeyFor(title, artist, album)` 把同一录音在网易/QQ/酷狗的 ID 汇总为 `Map<AggregatePlatform, String>` 并以稳定 `track.id` 为键缓存（上限 2000 条）。
- `resolveDetailed()` 优先读缓存，冷启动/歌单冷启动 miss 时用 `withTimeoutOrNull(2_000L)` 快速补搜 `recoverPlatformIds(track)`，随后把 `platformIds` 与 `artists` 传入 `AggregateResolveRequest`。
- `AggregateScheduler` 按 `spec.effectivePlatforms` 与 `request.effectivePlatformIds` 交集匹配后端，只把匹配平台的 ID 交给对应后端（例：纯酷狗 ID 只路由 `xinghai-kg`，不把酷狗数字 ID 当网易 ID 发给 `gdstudio-wy`）。确定性验证见 `provider/runtime/src/desktopTest/.../AggregateCrossPlatformResolveTest.kt`。

## 三、长青上游接入结论（K6.24-F，P1 不阻塞 P0）

- 仓库 `provider/changqing/ChangqingIndependentProvider` 是 CC 替代壳，不是真实长青 VIP 上游；`provider/sourceupdate/.../CommunitySourceRegistry.kt`、`CommunityDomainAudit.kt`、`config/source-catalog/candidates.json` 中未找到零配置可调用的真实长青 VIP API 端点及公开签名规则。
- `SourceUpdateDefaults.CATALOG_URL` 指向 `raw.githubusercontent.com/.../master/...`，master 的 `source-catalog.json` 实测 `"sources": []` 且该域名在大陆宽带可达性差，严禁把远端 GitHub raw 拉取作为默认零配置播放路径，也不改 master。
- 结论：**本阶段未接入长青真实上游，也未打包内置长青脚本**（P1 顺延）；绝不把 CC 壳冒充长青 VIP 上游，相关调研结论保留在审计台账中。

## 四、实测状态与证据分层

6 个后端的真实网络逐首解析/流预检结果见 `05-real-network-chinese-corpus.md` 与 `docs/evidence/k6-24/k6-24-real-network-30-songs.json`。预检通过仅表示 `STREAM_HEADER_VERIFIED`，不代表全曲解码、Media3 播放器播放或真机出声。
