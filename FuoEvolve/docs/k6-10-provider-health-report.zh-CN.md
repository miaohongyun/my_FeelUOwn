# K6.10 · 既有默认 Provider 健康复核报告

## 1. 范围与口径

复核对象为 K6.9 的 19 个默认启用 Provider。K6.10 新安装默认集为 17 个：忆音、星海两个零可播放来源被移出默认启用集合，但目标与 Provider 保留。证据按阶段标注：本阶段没有重测的来源只沿用 K6.5/K6.6/K6.7/K6.9 既有证据，不写成 K6.10 新验收；所有网络证据区分本机直连、本机代理（`remote=127.0.0.1`）与未测试，不声称中国大陆网络；ffmpeg 解码不等于 Android 播放器验收。

## 2. 复核表

| Provider | 既有证据阶段 | K6.10 复核结果 | 当前处置 |
|---|---|---|---|
| `netease` / `qqmusic` / `bilibili` | 历史默认源，K6.2~K6.4 阶段 | 本阶段未重测 | 保留默认；不虚构新结果 |
| `modeb` | 历史默认源（电台/FLAC 路由） | 本阶段未重测 | 保留默认；普通关键词搜索不产生额外请求 |
| `jamendo` | K6.5 起默认开放曲库 | 本阶段未重测 | 保留默认；来源 labelled 开放曲库，不冒充商业原版 |
| `changqing-independent` | K6.5：Audius 真实搜索/重取/响应/解码 | 本阶段未重测 | 保留默认 |
| `stellarwave-independent` | K6.5：ccMixter 直连验收 | 本阶段未重测 | 保留默认；中文命中极少，已如实记录 |
| `yuanli-independent` | K6.5：open.audio 直连验收 | 本阶段未重测 | 保留默认 |
| `changqing-fma` | K6.6：FMA 直连验收 | 本阶段未重测 | 保留默认；中文仅少量田野录音 |
| `nianxin-scottbuckley` | K6.6：Scott Buckley 完整曲目 CC BY 4.0 | 本阶段未重测 | 保留默认 |
| `qdy-opengameart` | K6.6：OpenGameArt 逐作品 CC 许可 | 本阶段未重测 | 保留默认 |
| `changqing-internetarchive` | K6.7/K6.9：IA 代理取证 | K6.10 真实搜索命中 `lpmr-liu-fang`（PDM 1.0），作品与录音依据均未核验，被隔离 | 保留默认（目标还有 Audius/FMA 可播放来源）；IA 条目不得标为权利已核实 |
| `tongyi-wikimedia` | K6.7：Wikimedia Commons 代理取证 | K6.10 真实复核 `pageid=94087451`，Public domain，Range 206 与 ffmpeg 10 秒通过 | 保留默认；代理证据不写成直连 |
| `yuningxi-incompetech` | K6.7：Incompetech 直连验收 | K6.10 复核 `pieces=1443`、`chinese_hits=7`、选中 `Shenyang.mp3`，Range 206 `application/octet-stream` 16 字节、ffmpeg 10 秒通过 | 保留默认；仅民族器乐，无中文人声 |
| `fish-music-openmusicarchive` | K6.7：Open Music Archive 直连验收 | K6.10 复核命中 `Pinetop's Blues`，Range 206 与 ffmpeg 10 秒通过 | 保留默认；不含中文曲目 |
| `fish-music-openverse` | K6.7：匿名检索空结果/429 | K6.10 HTTP 200 但 body 为异常页面，`parsed tracks=0`，不伪造曲目 | 只注册不默认启用；429 归类 `RateLimited` |
| `nianxin-preview` | K6.5：Apple 30 秒试听 | 本阶段未重测 | 只注册不默认启用；不冒充完整曲目 |
| `yiyin-chinesepop` | K6.8/K6.9：IA 中文流行代理取证 | K6.10 《余生》4 文件全部 `RIGHTS_UNVERIFIED`，真实可播放 0 | 目标 PARTIAL；移出新安装默认集，默认搜索降权，Provider 保留 |
| `xinghai-historical` | K6.8/K6.9：IA 78rpm 代理取证 | K6.10 复核 11 条（含《光明行》与 4 条 LOC）全部隔离，真实可播放 0 | 目标 PARTIAL；移出新安装默认集，默认搜索降权，Provider 保留 |
| `suyin-audiomusic` | K6.9：IA `audio_music` 代理取证 | K6.10 最终重跑的生产搜索样本 20 条全部被权利隔离；用已知通过准入的 `nizamdredd-belladonna`（作者自发布 CC BY-NC-ND）复核播放链路，Range 206 + 解码通过，测试明确标注非本次搜索命中 | 保留默认，但搜索命中不稳定；仅播放，不推导下载许可 |
| `music-downloader-v6-legal` | K6.9：IA `opensource_audio` 代理取证 | K6.10 前次抽样选中 CC0 自发布条目、最终重跑选中 CC BY-NC-ND 自发布条目；两者 `resolve host=archive.org`、Range 206 `audio/mpeg`、ffmpeg 10 秒通过；下载落盘由本地 HTTP 服务器闭环测试 | 保留默认；逐曲许可与 UNKNOWN 拒绝不变 |

## 3. 失败分类与请求头

- `ProviderFailureKind` 新增 `RateLimited`，用户文案为「音源请求过于频繁，请稍后重试」；HTTP 429、业务码 429、错误消息含 `rate limited` / `too many requests` / 「请求频繁」/「限流」均映射为 `RateLimited`。
- 社区 Provider 的 `CommunityFailure` 新增 `RateLimited`，15 处失败映射统一；HTTP 500 仍归类 `Upstream`，网络异常仍归类 `Network`，不与限流混淆。
- 既有请求头、超时、SSRF 与网络 Gateway 限制未放宽；IA 播放地址改走 `followRedirects=false` 的受控客户端（见 `k6-10-ia-playback-redirect-security-report.zh-CN.md`）。

## 4. 重复曲目与来源身份

- 中文真实指标中 `source_duplicate_rate=0.931`，高重复率来自同一 IA 条目多文件与不同查询命中同一曲库，已如实记录，不伪造为独立来源。
- 每个 Provider 保留独立 ID、Factory、展示名与实际来源身份；不为补数量把同一曲库复制成多个 Provider。
- 13 目标矩阵中 `noTwoTargetsShareProviderOrIndependentSource` 约束保持（见 K6.7/K6.8 矩阵测试）。

## 5. 处置结论

- 零可播放来源：`yiyin-chinesepop`、`xinghai-historical` 已降权并移出新安装默认集；`fish-music-openverse`、`nianxin-preview` 继续只注册不默认。
- 未删除任何目标或 Provider；没有未经授权修改历史准入状态、`master` 或推送。
- 未做真机、模拟器、adb、设备抓包、设备网络切换或中国大陆家庭网络验收。
