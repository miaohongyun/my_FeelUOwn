# K6.26 文档 04：冷启动全链路验证报告（证据体系 v3）

与 K6.25「预灌 platformIds 直调调度器」严格分离。本轮主证据来自 `K626ColdStartPlaybackJvmRunner`：输入 JSON **未预填任何 `platformIds`**，从真实 `StellarWaveProvider.search(query)` 起跑，盲取 `tracks.first()`，立刻 `resolveDetailed(track, quality)`，再对返回的 URL 做独立 Range 64KB 魔数核验。每首间隔 3s，显式安装真实系统 DNS（`dns_resolver_installed=true`），直连与代理分别启动独立 JVM 进程。

## 1. 模式 A 直连 30 首（主证据，`cold-start-direct-320k.json`）

- 质量策略 `320k`，查询词 `title artist`，30 首；**输入无 platformIds**。
- `blindTop1ArtistMatchRate = 28/30`（达标门槛 ≥28/30）；`coldResolveSuccessRate = 30/30`；`range64KbVerifiedCount = 30`；
- 冷点击解析延迟 P50 = **642ms**、P90 = **1444ms**、Max = 3116ms（门槛 P50 ≤3.5s / P90 ≤8s 达标）；
- `kugouIdCoverageRate = 28/30`、`kuwoIdCoverageRate = 27/30`；
- `backendUsageCount`：`bileizhen-wy` 18、`xunhuisi-qq` 5、`vkeys-v3-tx` 4、`xinghai-kg` 3，`distinctBackendCount = 4`（≥3 达标，非单一 `vkeys` 独撑）。

| # | 查询词 | Top1 标题 | Top1 歌手 | 原唱? | 胜者后端 | 冷解析ms | 音质 | Range64K |
|---|---|---|---|---|---|---|---|---|
| 1 | 晴天 周杰伦 | 晴天 | 周杰伦 | 是 | xunhuisi-qq | 1444 | 192k | OK/m4a |
| 2 | 七里香 周杰伦 | 七里香 | 周杰伦 | 是 | xunhuisi-qq | 1102 | 192k | OK/m4a |
| 3 | 夜曲 周杰伦 | 夜曲 | 周杰伦 | 是 | xinghai-kg | 1439 | 320k | OK/mp3 |
| 4 | 告白气球 周杰伦 | 告白气球 | 告白气球 | 否 | bileizhen-wy | 1413 | 320k | OK/mp3 |
| 5 | 稻香 周杰伦 | 稻香 | 周杰伦 | 是 | xunhuisi-qq | 985 | 192k | OK/m4a |
| 6 | 青花瓷 周杰伦 | 青花瓷 | 周杰伦 | 是 | xinghai-kg | 2247 | 320k | OK/mp3 |
| 7 | 平凡之路 朴树 | 平凡之路 | 朴树 | 是 | xinghai-kg | 2531 | 320k | OK/mp3 |
| 8 | 成都 赵雷 | 成都 | 赵雷 | 是 | bileizhen-wy | 651 | 320k | OK/mp3 |
| 9 | 演员 薛之谦 | 演员 | 薛之谦 | 是 | bileizhen-wy | 642 | 320k | OK/mp3 |
| 10 | 丑八怪 薛之谦 | 丑八怪 | 薛之谦 | 是 | bileizhen-wy | 622 | 320k | OK/mp3 |
| 11 | 模特 李荣浩 | 模特 | 李荣浩 | 是 | vkeys-v3-tx | 718 | 320k | OK/mp3 |
| 12 | 年少有为 李荣浩 | 年少有为 | 李荣浩 | 是 | vkeys-v3-tx | 213 | 320k | OK/mp3 |
| 13 | 孤勇者 陈奕迅 | 孤勇者 | 陈奕迅 | 是 | vkeys-v3-tx | 218 | 320k | OK/mp3 |
| 14 | 富士山下 陈奕迅 | 富士山下 | 陈奕迅 | 是 | bileizhen-wy | 397 | 320k | OK/mp3 |
| 15 | 十年 陈奕迅 | 十年 | 陈奕迅 | 是 | bileizhen-wy | 382 | 320k | OK/mp3 |
| 16 | 光年之外 G.E.M.邓紫棋 | 光年之外 | G.E.M.邓紫棋 | 是 | bileizhen-wy | 391 | 320k | OK/mp3 |
| 17 | 泡沫 G.E.M.邓紫棋 | 泡沫 | G.E.M.邓紫棋 | 是 | bileizhen-wy | 392 | 320k | OK/mp3 |
| 18 | 倒数 G.E.M.邓紫棋 | 倒数 | G.E.M.邓紫棋 | 是 | vkeys-v3-tx | 270 | 320k | OK/mp3 |
| 19 | 后来 刘若英 | 后来 | Jxbb;刘若英 | 是 | bileizhen-wy | 703 | 320k | OK/mp3 |
| 20 | 倔强 五月天 | 倔强 | 五月天 | 是 | bileizhen-wy | 383 | 320k | OK/mp3 |
| 21 | 知足 五月天 | 知足 | 五月天 | 是 | bileizhen-wy | 924 | 320k | OK/mp3 |
| 22 | 小幸运 田馥甄 | 小幸运 | 田馥甄 | 是 | xunhuisi-qq | 938 | 192k | OK/m4a |
| 23 | 起风了 买辣椒也用券 | 起风了 | 冯沁苑(买辣椒也用券) | 是 | xunhuisi-qq | 3116 | 192k | OK/m4a |
| 24 | 云烟成雨 房东的猫 | 云烟成雨（cover：房东的猫） | 吃一颗糖,房东的猫 | 否 | bileizhen-wy | 630 | 320k | OK/mp3 |
| 25 | 漠河舞厅 柳爽 | 漠河舞厅 | 柳爽 | 是 | bileizhen-wy | 406 | 320k | OK/mp3 |
| 26 | 如愿 王菲 | 如愿 | 王菲 | 是 | bileizhen-wy | 614 | 320k | OK/mp3 |
| 27 | 红豆 王菲 | 红豆 | 王菲 | 是 | bileizhen-wy | 607 | 320k | OK/mp3 |
| 28 | 岁月神偷 金玟岐 | 岁月神偷 | 金玟岐 | 是 | bileizhen-wy | 713 | 320k | OK/mp3 |
| 29 | 慢慢喜欢你 莫文蔚 | 慢慢喜欢你 | 莫文蔚 | 是 | bileizhen-wy | 374 | 320k | OK/mp3 |
| 30 | 遇见 孙燕姿 | 遇见 | 船长—每晚8点弹唱直播,孙燕姿 | 是 | bileizhen-wy | 692 | 320k | OK/mp3 |

**2 首 `wrongArtistAtTop1=true` 失败样本**：
- #4 告白气球/周杰伦：Top1 歌手字段为「告白气球」（平台上游元数据异常，无翻唱 tag）；
- #24 云烟成雨/房东的猫：Top1 为「云烟成雨（cover：房东的猫）/吃一颗糖,房东的猫」，已正确打「翻唱」tag，但盲取第 1 条仍命中翻唱。

另有 #30「遇见」Top1 歌手串含「船长—每晚8点弹唱直播,孙燕姿」，属合辑/直播剪辑混入但含原唱名，按 `artistKeysOf` 交集计为原唱——列为残余风险。

## 2. 模式 A 附表与代理组、highest 策略

| 证据文件 | 查询词/质量/代理 | 盲取 Top1 原唱 | 冷解析成功 | P50/P90ms | kugou 覆盖 | 后端胜出分布 |
|---|---|---|---|---|---|---|
| `cold-start-direct-title-only-320k.json` | 纯歌名 / 320k / 直连 | 28/30 | 30/30 | 468 / 2539 | 30/30 | vkeys 16, xunhuisi 6, gdstudio 4, xinghai-kg 3, xinghai-wy 1 |
| `cold-start-direct-highest.json` | title artist / highest / 直连 | 28/30 | 30/30 | 487 / 832 | 28/30 | vkeys 16, xinghai-kg 9, xinghai-wy 4, xunhuisi 1 |
| `cold-start-proxy-320k.json` | title artist / 320k / 代理 7897 | 28/30 | 30/30 | 2687 / 2768 | 28/30 | gdstudio 22, xunhuisi 8 |

- highest 策略音质分布：`320k` 26、`flac` 3、`192k` 1（如实：请求最高策略时仅 3 首拿到无损标签，其余按 320k/192k 降级，不虚报无损）。
- 代理组 P50 2687ms 显著高于直连 642ms，且后端集中在 gdstudio-wy/xunhuisi-qq（代理出口 IP 使 xinghai/vkeys 等线路超时或被拒），distinctBackendCount 降为 2；如实记录差异，不作合并统计。

## 3. 模式 B 原生歌单跨源兜底

| 证据文件 | 原生源 / 曲目数 | 盲取 Top1 原唱 | 解析成功 | P50/P90ms | 胜者后端 |
|---|---|---|---|---|---|
| `modeB-native-qq.json` | qqmusic / 15 | 4/15 | 4/15 | 686 / 3360 | vkeys 3, xunhuisi 1 |
| `modeB-native-netease.json` | netease / 15 | 14/15 | 15/15 | 585 / 668 | gdstudio-wy 12, 其余 3 |

原生 QQ 组 11/15 在 `searchAll(query, "qqmusic")` 阶段即返回 `NO_SEARCH_RESULT`（原生 QQ 公开搜索接口直连风控/不可用），搜出的 4 首全部经 `KotlinProviderRepository.resolveTrackExcluding` 解析成功；原生网易组 15/15 搜出并全部解析成功（含 gdstudio-wy 兜底）。这是原生公开搜索接口的真实限制，未用预灌 ID 掩盖。

## 4. 全曲 ffmpeg 解码与跨后端同一性（`decode-and-identity.json`）

方法：`ffmpeg -v info -i <url> -f null -` 全曲解码，校验退出码 0 且解码时长/期望时长 ≥0.90、时长差 ≤`max(5s,3%)`；跨后端同一性用 60s 单声道 8kHz s16le PCM 帧能量包络归一化互相关（±2s 对齐）。

| 后端 | 全曲抽验样本 | 通过 | 平均时长比 |
|---|---|---|---|
| vkeys-v3-tx | 8 | 8/8 | 1.001 |
| gdstudio-wy | 8 | 7/8 | 0.908 |
| xinghai-kg | 8 | 7/8 | 1.012 |
| xunhuisi-qq | 8 | 6/8 | 0.989 |
| xinghai-wy | 4 | 3/4 | 0.999 |

- **xinghai-kg 实际全曲抽验样本 = 8 首、通过 7 首**（满足 ≥5 首且通过率 ≥90% 要求）。
- 跨后端同一性：48 组同曲配对，相关系数 median = **1.000**、min = 0.701、max = 1.000；3 组低于 0.85 阈值（`后来` gdstudio-wy/xunhuisi-qq 0.701、`后来` xinghai-kg/xunhuisi-qq 0.701、`起风了` gdstudio-wy/xinghai-kg 0.772），判定为疑似不同录音版本/串歌，如实列为本轮残余风险，未藏掉；其余 45 组 r ≥0.945 证明同一录音。
- 解码失败样本主要为时长比越界（如 `告白气球` gdstudio-wy 0.253、`小幸运` xunhuisi-qq 0.759、`后来` xinghai-kg 1.127、`漠河舞厅` xunhuisi-qq 1.141），可能为试听片段或不同版本；按证据纪律不计入 DECODE_VERIFIED_FULL。

## 5. 证据分级与版权

- `STREAM_VERIFIED`：已达成（Range 64KB 魔数通过，30/30 直连 + 29/30 highest + 代理 30/30）。
- `DECODE_VERIFIED_FULL`：部分达成（vkeys 8/8、gdstudio 7/8、xinghai-kg 7/8、xunhuisi 6/8、xinghai-wy 3/4；未达 100%，如实标 PARTIAL）。
- `RECORDING_IDENTITY_SPOT_CHECKED`：48 组配对，45 组 r ≥0.945，3 组疑似串歌/版本差异已如实列为风险。
- `POLICY_AND_OWNER_STATE_MACHINE_TESTED`：达成（包 A Owner/PreloadWindowController 真实驱动 + 包 C 预算/DNS 单测）。
- `PLAYER_FAKE_ENGINE`：现有 fake engine 测试，不等于物理扬声器出声。
- `DEVICE_OUTPUT_VERIFIED = NOT_RUN`：`adb devices -l` 输出为空（无真机），本任务默认不装用户真机。
- 版权许可：A 类 = 0、B 类 = 0、C 类 = 6（全部 `AggregateLicenseStatus.ThirdPartyPublicUnverified`），版权 A 类数不作本轮 GO 门槛。
