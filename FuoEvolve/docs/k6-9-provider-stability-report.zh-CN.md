# K6.9 · 既有音源稳定性与播放体验复核报告

## 1. 复核范围

默认启用 Provider（K6.9 默认配置 v6，共 19 个）：

`netease`、`qqmusic`、`bilibili`、`modeb`、`jamendo`、`changqing-independent`、`stellarwave-independent`、`yuanli-independent`、`changqing-fma`、`nianxin-scottbuckley`、`qdy-opengameart`、`changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`、`yiyin-chinesepop`、`xinghai-historical`、`suyin-audiomusic`、`music-downloader-v6-legal`。

检查维度：来源身份、搜索、URL 重取、请求头、HTTP 403/404/429/5xx 分类、超时、Range、重定向、健康状态、播放失败切换、重复结果、排序、许可与下载门禁。

## 2. 本阶段实际执行的验证

### 2.1 全量自动化回归

- `./gradlew allTests`：3,179 个 testcase，0 失败、0 错误、0 跳过；
- 覆盖 `provider/community`、`provider/changqing`、`provider/sourceupdate`、`feature/playback`、`shared` 等模块；
- 包括搜索、解析、错误分类、429/403/超时 Mock 测试、播放失败回退、下载门禁、默认配置迁移等既有回归用例。

### 2.2 本阶段重新执行的真实网络测试（本机代理 127.0.0.1:7897）

| Provider | 结果 | 证据 |
|---|---|---|
| `xinghai-historical` | 搜索 9 条；《光明行》Range 206 `audio/x-wav`；ffmpeg 10s 通过 | `K68ChineseSourcesRealApiTest` |
| `yiyin-chinesepop` | 搜索命中 1 条；4 首均 `RIGHTS_UNVERIFIED`；可播放 0（预期） | `K68ChineseSourcesRealApiTest` |
| `suyin-audiomusic` | 搜索/解析/PDM 1.0；Range 206 `audio/mpeg`；ffmpeg 10s 通过 | `K69NewProvidersRealApiTest` |
| `music-downloader-v6-legal` | 搜索/解析/PDM 1.0；Range 206 `application/ogg`；ffmpeg 10s 通过 | `K69NewProvidersRealApiTest` |

### 2.3 既有真实证据沿用说明

`changqing-independent`、`stellarwave-independent`、`yuanli-independent`、`changqing-fma`、`nianxin-scottbuckley`、`qdy-opengameart`、`changqing-internetarchive`、`tongyi-wikimedia`、`yuningxi-incompetech`、`fish-music-openmusicarchive`、`jamendo`、`netease`、`qqmusic`、`bilibili`、`modeb` 的最近真实网络证据分别来自 K6.5/K6.6/K6.7/K6.8 报告；**本阶段没有逐个重新打真实网络**，只做自动化回归。不得把“自动化回归通过”写成“本阶段重新真实网络验收通过”。

## 3. 检查结论

| 检查项 | 结论 |
|---|---|
| 来源身份 | 社区替代 Provider 均有独立 `source-identity` / 标签；没有重复曲库换 ID |
| 搜索与详情重取 | 新增两个 Provider 均实现搜索 + `resolve()` 重取元数据；既有 Provider 回归通过 |
| 请求头 | 新增 Provider 显式 `User-Agent`；IA 播放前校验请求同样携带 UA |
| 403/404/429/5xx | 既有 `fetchCommunityText` 分类为 `Network` / `Upstream`；新增 Provider 复用同一分类，429 不写成成功 |
| 超时 | 新增 API 14 秒；元数据最多重试 2 次、间隔 250ms；无无限重试 |
| Range | 真实测试 Range 206，返回 16 字节（`bytes=0-15`） |
| 重定向 | 新增与 IA 相关 Provider 逐跳校验，跨主机拒绝；`followRedirects=false` |
| 健康状态 / 失败回退 | 既有 `feature/playback` 跨 Provider 失败转移测试回归通过；未改坏 |
| 重复与排序 | 新馆藏与既有来源不同；相关性排序使用 `ChineseQuerySupport`，不按 Provider 数量提升优先级 |
| 许可与下载 | 所有在线来源默认 `downloadLicense=false` / `UNKNOWN`；V6 仅明确公有领域逐曲允许；下载统一走 `evaluateDownloadPermission()` |
| 代理证据边界 | 新增真实证据均为本机代理，不写成直连或中国大陆网络 |

## 4. 已知问题与风险

1. `yiyin-chinesepop` 真实可播放为 0：这是版权准入整改结果，不是接口故障；若产品仍需要现代中文流行覆盖，需要找到可核实授权链的新来源。
2. `xinghai-historical` 78rpm 馆藏放行仍依赖上游许可元数据，法律级授权链未核实。
3. 既有 15 个默认 Provider 未在本阶段重新逐个真实网络验证，只能引用历史证据与自动化回归。
4. 所有真实证据均为桌面环境，不是 Android 播放器；设备与大陆网络验收仍延期。
5. 本阶段未做真实下载落盘验收（V6 只验证解析、Range、许可字段与统一门禁）。

## 5. 结论

本阶段全量自动化回归通过，新增两个 Provider 的搜索、解析、Range、解码真实链路通过，IA 相关来源的 URL 安全与版权准入已加固；未发现默认启用空壳或仅搜索可用的新增来源。既有来源的真实网络稳定性仍需在最终设备与大陆网络专项中统一复验。
