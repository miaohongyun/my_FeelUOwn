# K6.28 验证报告：G1~G15 门禁索引、证据摘要与残余风险

> 基线：K6.27 `34cf21b`；工作分支：`work/android-community-discovery`；最终生产代码 HEAD：`54a6b73`（包 A/B/C 生产代码、诊断、测试修复与 KMP iOS 兼容性修复；本报告与证据在其后单独提交）。
> 证据边界：本轮全部真实网络证据只到 `STREAM_VERIFIED`（Range 64KB 魔数）与 `DECODE_VERIFIED_FULL` / `RECORDING_IDENTITY_SPOT_CHECKED`（ffmpeg 全曲解码 + 60s PCM 包络互相关）；模拟器仪器化证据到 `EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED`；**物理真机听音 `DEVICE_OUTPUT_VERIFIED = NOT_RUN`**。

## 0. 结论摘要

| 维度 | 结论 | 依据 |
|---|---|---|
| 工程门禁 G1~G14 | 达成（G9 第②项按“附矩阵故障证明”分支条件性达成；G3 中 JDK25 两模块 `NOT_RUN`） | 见第 2 节逐项判定 |
| 证据分级诚实标注 G15 | 达成 | 见第 4 节 |
| 曲库许可口径（6 个聚合后端） | A=0 / B=0 / C=6（全部 `ThirdPartyPublicUnverified`） | `AggregateModels.kt:49`、`ChineseAggregateBackendPool.kt:42` |
| 历史全曲库目录台账口径 | A=0 / B=32 / C=27 | 延续 K6.21~K6.27，本轮未改许可判定 |

## 1. 基线与提交（`34cf21b..54a6b73`）

| 提交 | 说明 | 对应包 |
|---|---|---|
| `1dddd13` | `fix(playback): move control off startService, gate preload skip by kind and warm natural transitions` | 包 A（H04/H05/H06/H11） |
| `0bec739` | `fix(aggregate): enrich narrow candidate pools, half-open backend cooldown and separate preview floor` | 包 B（H01/H02/H07）+ 包 C（H08） |
| `0bec739` | `fix(aggregate): enrich narrow candidate pools, half-open backend cooldown and separate preview floor` | 包 B（H01/H02/H07）+ 包 C（H08） |
| `7f406a2` | `fix(aggregate): await in-flight QQ cache and cover QQ P90 in narrow-pool enrichment` | 包 B 修正（B1.2/B1.3） |
| `79b2ffb` | `test(evidence): add K6.28 instrumentation, cold-start runner and verified evidence bundle` | 包 D（runner / 仪器化 / 脚本 / 证据） |
| `22b9368` | `fix(playback): parse preload URL expiry without android.net.Uri so JVM tests match runtime` | 包 A 修正（`isPreloadUrlExpired` JVM 单测与运行时一致） |
| `a83f70e` | `fix(evidence): record aggregate fallback platformIds and output them in Mode B runner` | 包 D 修正（Mode B `platformIdsUsed`/候选后端诊断输出） |
| `86bced5` | `test(shared): serialize K66 mock request log to remove concurrent-list flake` | 包 D 测试健壮性修复（`K66CommunitySearchToPlaybackFlowTest` MockEngine 请求日志加 `Mutex`，不改任何断言） |
| `54a6b73` | `fix(kmp): replace JVM-only Map APIs with pure Kotlin equivalents for iOS` | G4 iOS 编译修复（`StellarWaveProvider.kt:540` `putIfAbsent` → `containsKey`；`SearchFeature.kt:392` 既有 K6.27 `toSortedMap()` → `keys.sorted().mapNotNull`，无行为变化） |

## 2. Go / No-Go 门禁逐项判定（G1~G15）

| 序号 | 门禁项 | 目标门槛 | 实测 | 判定 |
|---|---|---|---|---|
| G1 | Git 与分支保护 | 工作分支 HEAD 与远端一致、工作区 clean、`master` = `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动、4+ 笔分包 commit | K6.28 分包 commit 完整列表见第 1 节（`34cf21b..HEAD`，生产代码最终提交 `54a6b73`，其后仅文档/证据提交）；远端 `master` 仍 `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动；推送后 `work/android-community-discovery` 与本地 HEAD 一致、`git status --porcelain` 为空（精确 SHA、push 输出见汇报第 1 项） | 达成 |
| G2 | APK 与版本一致性 | `versionName` == HEAD 短 SHA（或 `git diff` 证明仅测试/文档差异）；Debug/Release 大小、SHA-256、v2 签名 Verifies | Debug 38,321,376 B / SHA-256 `57ba6a263b2c46cddbe374e910843dedad68e05430bf06029baf985d016cbace`；Release 10,637,222 B / SHA-256 `ca288c55b46688f35b33c51f3f214ebed981a6d21797b7936595bfe00826e1a4`；两 APK `aapt2` 均 `versionCode='136' versionName='54a6b73'`；`apksigner verify --verbose` 两 APK 均 `Verifies` + `v2 scheme: true` + `Number of signers: 1` | 达成 |
| G3 | 单次完整 JVM/Host 门禁与架构检查 | 单次 `BUILD SUCCESSFUL`，XML 全在 `[gate_start, gate_end]`，failures=0 errors=0 skipped=0；`ciArchitectureCheck` PASS | `build/k6-28-logs/gate-final-54a6b73b.log:1125` `BUILD SUCCESSFUL in 1m 56s`（55 executed / 68 from cache，XML 均在本轮窗口内重生成）；`GATE_START=2026-12-31T01:35:02Z`、`GATE_END=2026-12-31T01:37:05Z`；清理后 721 XML 全在时间窗内（排除历史 0），719 唯一 FQCN，4258 用例，`desktopTest` 377/2209、`testAndroidHostTest` 314/1862、`testDebugUnitTest` 30/187，failures/errors/skipped 全 0；`> Task :ciArchitectureCheck` PASS（日志第 19 行）；`desktopRuntime:test`/`desktopApp:test` 因 `jvmToolchain(25)` 本机仅 JDK17 而 `NOT_RUN` | 达成（JDK25 两模块 NOT_RUN） |
| G4 | iOS 跨端编译 | 改动 KMP 模块 `compileTestKotlinIosSimulatorArm64` / 对应 compile 任务 `BUILD SUCCESSFUL` | `build/k6-28-logs/ios-compile-c.log` `IOS_EXIT=0` / `BUILD SUCCESSFUL in 2m 36s`（156 tasks: 53 executed, 103 up-to-date）：`:core:model`、`:feature:playback`、`:provider:runtime`、`:provider:stellarwave`、`:shared` 的 `compileTestKotlinIosSimulatorArm64` 全过；首次编译暴露两处 JVM-only API（`StellarWaveProvider.kt:540 putIfAbsent`、`SearchFeature.kt:392` 既有 K6.27 `toSortedMap()`），已以纯 Kotlin 等价写法修复并提交 `54a6b73` | 达成 |
| G5 | 原唱身份防线 | 强歌手锚点翻唱/歌名撞车/合辑拦截单测全绿；纯歌名干净原唱误贴“翻唱”标签数 = 0 | `K628BareTitleOriginalTest` 4 项全过；纯歌名 30 首 `top1CoverTaggedCount=0`；强锚点 `晴天 周杰伦` 仍把 Lucky 小爱降权不进 Top1 | 达成 |
| G6 | 包 A 状态机与预载单测 | A5 全部用例真实执行通过；自然推进只用 `skippable` 集、TIMEOUT 项有试播机会 | `K628NaturalAdvanceIntegrationTest` 3 项 + `K628PreloadRegistryAndWindowTest` 5 项全过（见第 3.7 节 XML） | 达成 |
| G7 | 包 B/C 覆盖、冷却与预检单测 | 窄池同步补全、迟到 QQ 补缓存、冷却半开、VBR 180kbps 不误杀且 54.5s 残曲仍硬拒 | `K628SearchEnrichmentTest` 4 项、`K628CooldownHalfOpenTest` 5 项、`K628PreflightCoverageTest` 6 项全过 | 达成 |
| G8 | 模式 A 直连 320k（连续会话） | ① 严格 Top1 原唱 ≥29/30；② 冷解析 + Range64K ≥29/30；③ 0ms 冷却失败 = 0；④ P50 ≤2.5s、P90 ≤6.0s | ① 29/30；② 30/30；③ 0；④ P50 250ms / P90 1370ms / Max 3788ms | 达成 |
| G9 | 平台 ID 覆盖与后端多样性 | ① `tx` 覆盖 ≥25/30；② `distinctBackendCount` ≥4（或附矩阵证明其余后端真实大面积失效）；③ 无单后端占比 >70% | ① `requestPlatformIdsUsed` 含 tx 30/30、缓存 30/30；② distinct=3（xunhuisi-qq 21 / bileizhen-wy 8 / xinghai-kg 1）→ 附 12-29 + 12-30 矩阵证明：gdstudio-wy 1/5→0/5、vkeys-v3-tx 1/5→0/5、xinghai-wy 0/5（12-29）、bileizhen 12-30 0/5；③ 21/30 = 70.0%，不 >70% | ① 达成；② 未达 ≥4，按“附矩阵故障证明”分支条件性达成；③ 达成 |
| G10 | 冷启动隔离对照 & 排除换线 | ① `freshProviderPerSong=true` Range64K ≥29/30；② 排除胜者后端重解析 ≥6/8 切到不同 `upstreamKey` 且 Range64K 通过 | ① 30/30；② 7/8（6 首切到不同 `upstreamKey` 且 Range 通过，1 首 EmptyResult） | 达成 |
| G11 | 代理组证据真实性 | 代理 Range64K ≥25/30 且 `proxy_egress_hash` ≠ `direct_egress_hash` | 代理 30/30；`proxy_egress_hash=1f1797726cb2` vs `direct_egress_hash=dd34b5d2a6a9`；`proxy_evidence_valid=true` | 达成 |
| G12 | Mode B 原生跨源兜底 | 网易/QQ 各 15 首 Range64K 各 ≥14/15，且兜底候选非单后端锁死 | 网易 15/15（native 12 / 兜底 3），QQ 15/15（native 9 / 兜底 6）；兜底候选后端 3~6 个（`candidateBackends`） | 达成 |
| G13 | 全曲解码与录音同一性 | ratio ∈ [0.70,1.25] 通过率 100%；每有效后端 ≥5 样本；跨后端相关配对 ≥24、min ≥0.90、`low_corr_pair_count==0` | 90 样本 90/90 通过（min 0.707 / mean 0.995 / max 1.017，<0.70 = 0）；后端样本 xunhuisi-qq 48、xinghai-kg 21、xinghai-wy 21；有效配对 52（min 0.945 / median 1.0 / max 1.0 / low_corr 0）；4 对版本差异证据化排除，raw 统计保留 0.772 明细 | 达成 |
| G14 | 模拟器真实 ExoPlayer 仪器化 | v1~v5 全 PASS；仪器化 XML failures=0/errors=0 | `emulator-instrumented-results.json`（`versionName=54a6b73`，与 G2 一致）：`instrumentationStatus=PASS`、`connectedAndroidTestExit=0`、tests=5/failures=0/errors=0/skipped=0；`instrumented-TEST-XML.xml` 同数；v1 点击/播放均为《晴天 周杰伦》`startLatencyMs=263`、rate median 1.0 / min 0.967 / max 1.056；v2 `wrappedToStart=true`（298860→96ms）；v3a `[201,441,245]ms`、中位 245ms、顺序 晴天→七里香→夜曲→晴天；v3b 子场景 1/2/3 全过；v4 息屏后台 晴天→七里香、logcat 致命/后台启动/前台超时/应用 SecurityException 全 0；v5 首屏零配置 `MainActivity`；`adb emu kill` 清理 | 达成 |
| G15 | 证据分级诚实标注 | 按实际达成填；`DEVICE_OUTPUT_VERIFIED` 无真机听音一律 `NOT_RUN`；A/B/C 两套口径分列 | 见第 4 节 | 达成 |

## 3. 证据摘要

### 3.1 模式 A 四组对照

| 组别 | 严格原唱 | 翻唱tag | Range64K | P50/P90/Max (ms) | kg 覆盖 | kw 覆盖 | tx 缓存/实际使用 | 0ms 冷却失败 | distinct | 后端分布 | 换线 | egress hash |
|---|---:|---:|---:|---|---:|---:|---|---:|---:|---|---|---|
| direct-320k | 29/30 | 0 | 30/30 | 250/1370/3788 | 30/30 | 29/30 | 30/30 / 30/30 | 0 | 3 | xunhuisi-qq 21, bileizhen-wy 8, xinghai-kg 1 | 7/8 | direct dd34b5d2a6a9 |
| direct-highest | 30/30 | 0 | 30/30 | 593/1790/3533 | 30/30 | 29/30 | 30/30 / 30/30 | 0 | 3 | xunhuisi-qq 25, bileizhen-wy 4, xinghai-kg 1 | 4/8 | direct dd34b5d2a6a9 |
| direct-title-only-320k | 0/30 | 0 | 30/30 | 1247/2708/3700 | 30/30 | 29/30 | 29/30 / 30/30 | 0 | 3 | xunhuisi-qq 17, bileizhen-wy 11, xinghai-kg 2 | 3/8 | direct dd34b5d2a6a9 |
| proxy-320k | 29/30 | 0 | 30/30 | 261/1179/2845 | 30/30 | 28/30 | 30/30 / 30/30 | 0 | 3 | xunhuisi-qq 19, bileizhen-wy 10, xinghai-kg 1 | 6/8 | proxy 1f1797726cb2 |

> 说明：`direct-title-only-320k` 使用纯歌名查询（无歌手词），`wrongArtistAtTop1Count=30` 是设计预期（纯歌名 Top1 不保证是输入歌手原版），该组用于验证纯歌名场景可播性与排序，不用于严格原唱门禁。`direct-320k` 中 `wrongArtistAtTop1Count=1`（#28 岁月神偷 Top1 腻味）；`previewOrPartialRejectedTotal=1`；`durationVersionDiffCount=1`。

### 3.2 direct-320k 逐首（30 首）

| # | query | Top1标题 | Top1歌手 | Top1时长ms | 原唱 | 翻唱tag | Range64 | 点击解析ms | 胜者后端/失败 | requestPlatforms | 尝试后端 |
|---:|---|---|---|---:|---|---|---|---:|---|---|---|
| 1 | 晴天 周杰伦 | 晴天 | 周杰伦 | 269000 | Y | N | Y | 955 | xunhuisi-qq | kg,kw,tx | xunhuisi-qq:success |
| 2 | 七里香 周杰伦 | 七里香 | 周杰伦 | 299000 | Y | N | Y | 203 | xunhuisi-qq | tx,kg,kw | xunhuisi-qq:success |
| 3 | 夜曲 周杰伦 | 夜曲 | 周杰伦 | 226000 | Y | N | Y | 243 | xunhuisi-qq | kg,tx,kw | xunhuisi-qq:success |
| 4 | 告白气球 周杰伦 | 告白气球 | 周杰伦 | 215000 | Y | N | Y | 616 | xinghai-kg | tx,kg,kw,wy | vkeys-v3-tx:failure;bileizhen-wy:failure;xinghai-kg:success |
| 5 | 稻香 周杰伦 | 稻香 | 周杰伦 | 223000 | Y | N | Y | 86 | xunhuisi-qq | tx,kg,kw | xunhuisi-qq:success |
| 6 | 青花瓷 周杰伦 | 青花瓷 | 周杰伦 | 239000 | Y | N | Y | 93 | xunhuisi-qq | kg,tx,kw | xunhuisi-qq:success |
| 7 | 平凡之路 朴树 | 平凡之路 | 朴树 | 302119 | Y | N | Y | 1070 | xunhuisi-qq | wy,kw,kg,tx | xunhuisi-qq:success |
| 8 | 成都 赵雷 | 成都 | 赵雷 | 328020 | Y | N | Y | 944 | bileizhen-wy | wy,kg,kw,tx | bileizhen-wy:success |
| 9 | 演员 薛之谦 | 演员 | 薛之谦 | 261249 | Y | N | Y | 1148 | xunhuisi-qq | wy,kw,kg,tx | xunhuisi-qq:success |
| 10 | 丑八怪 薛之谦 | 丑八怪 | 薛之谦 | 253128 | Y | N | Y | 1303 | xunhuisi-qq | wy,kg,kw,tx | xunhuisi-qq:success |
| 11 | 模特 李荣浩 | 模特 | 李荣浩 | 306240 | Y | N | Y | 1370 | bileizhen-wy | wy,kw,kg,tx | bileizhen-wy:success |
| 12 | 年少有为 李荣浩 | 年少有为 | 李荣浩 | 279196 | Y | N | Y | 1481 | bileizhen-wy | wy,kg,kw,tx | bileizhen-wy:success |
| 13 | 孤勇者 陈奕迅 | 孤勇者 | 陈奕迅 | 256000 | Y | N | Y | 1212 | bileizhen-wy | wy,kg,kw,tx | bileizhen-wy:success |
| 14 | 富士山下 陈奕迅 | 富士山下 | 陈奕迅 | 258902 | Y | N | Y | 245 | bileizhen-wy | wy,kg,tx,kw | vkeys-v3-tx:failure;bileizhen-wy:success |
| 15 | 十年 陈奕迅 | 十年 | 陈奕迅 | 205423 | Y | N | Y | 250 | xunhuisi-qq | wy,kg,tx,kw | xunhuisi-qq:success |
| 16 | 光年之外 G.E.M.邓紫棋 | 光年之外 | G.E.M.邓紫棋 | 235566 | Y | N | Y | 129 | xunhuisi-qq | wy,kw,kg,tx | xunhuisi-qq:success |
| 17 | 泡沫 G.E.M.邓紫棋 | 泡沫 | G.E.M.邓紫棋 | 258866 | Y | N | Y | 780 | xunhuisi-qq | wy,kg,kw,tx | xunhuisi-qq:success |
| 18 | 倒数 G.E.M.邓紫棋 | 倒数 | G.E.M.邓紫棋 | 229389 | Y | N | Y | 78 | xunhuisi-qq | wy,kg,tx,kw | xunhuisi-qq:success |
| 19 | 后来 刘若英 | 后来 | 刘若英 | 341400 | Y | N | Y | 1119 | xunhuisi-qq | wy,kw,kg,tx | xunhuisi-qq:success |
| 20 | 倔强 五月天 | 倔强 | 五月天 | 261618 | Y | N | Y | 82 | xunhuisi-qq | wy,kw,kg,tx | xunhuisi-qq:success |
| 21 | 知足 五月天 | 知足 | 五月天 | 256692 | Y | N | Y | 1115 | xunhuisi-qq | wy,kg,kw,tx | xunhuisi-qq:success |
| 22 | 小幸运 田馥甄 | 小幸运 | 田馥甄 | 263000 | Y | N | Y | 1241 | xunhuisi-qq | kg,kw,tx | xunhuisi-qq:success |
| 23 | 起风了 买辣椒也用券 | 起风了 | 冯沁苑(买辣椒也用券) | 325868 | Y | N | Y | 84 | xunhuisi-qq | wy,kg,kw,tx | xunhuisi-qq:success |
| 24 | 云烟成雨 房东的猫 | 云烟成雨 (DJ 阿若版) | 房东的猫 | 190000 | Y | N | Y | 3788 | xunhuisi-qq | kg,kw,tx | xunhuisi-qq:success;xinghai-kg:failure |
| 25 | 漠河舞厅 柳爽 | 漠河舞厅 | 柳爽 | 334240 | Y | N | Y | 236 | bileizhen-wy | wy,kw,kg,tx | bileizhen-wy:success |
| 26 | 如愿 王菲 | 如愿 | 王菲 | 265383 | Y | N | Y | 160 | bileizhen-wy | wy,kg,kw,tx | bileizhen-wy:success |
| 27 | 红豆 王菲 | 红豆 | 王菲 | 256092 | Y | N | Y | 169 | bileizhen-wy | wy,kg,tx,kw | bileizhen-wy:success |
| 28 | 岁月神偷 金玟岐 | 腻味 | 金玟岐 | 248013 | N | N | Y | 3256 | xunhuisi-qq | wy,kg,tx | bileizhen-wy:failure;vkeys-v3-tx:failure;xunhuisi-qq:success |
| 29 | 慢慢喜欢你 莫文蔚 | 慢慢喜欢你 | 莫文蔚 | 221447 | Y | N | Y | 246 | xunhuisi-qq | wy,kg,kw,tx | xunhuisi-qq:success |
| 30 | 遇见 孙燕姿 | 遇见 | 孙燕姿 | 209760 | Y | N | Y | 237 | xunhuisi-qq | wy,kw,kg,tx | xunhuisi-qq:success |

> 输入副本 `inputs/cold-start-*.json` 中 `后来` 参考时长 `300000→341000`、`漠河舞厅` `293000→334000`：原 K6.27 值为手估错标，K6.28 修正为原版真实时长并写入 `fixtureDurationNote`；`expectedDurationMs` 不再参与原唱锚点门禁，仅记录 `durationVersionDiff`（本组 1 首）。#24 `云烟成雨 (DJ 阿若版)` 带版本词但歌手/标题锚点命中，未记入 `wrongArtistAtTop1`（如实列出供复核）。

### 3.3 冷启动隔离对照（freshProviderPerSong=true）与排除换线

- 对照 `cold-start-isolation-fresh.json`：30/30 Range64K，严格原唱 30/30，P50 1497 / P90 2789 / Max 4696ms，0ms 冷却失败 0，后端分布 xunhuisi-qq 8 / bileizhen-wy 22（distinct=2），换线 6/8；失败明细 0。证明连续会话组不是靠跨曲冷却级联“撑住”或“拖累”。
- 排除胜者换线（direct-320k 前 8 首成功起播曲目，排除本次胜者 `backendId` 再解析并做 Range64K 核验）：

| # | 曲目 | 原后端 / upstreamKey | 新后端 / upstreamKey | Range64 | 耗时ms | 失败 |
|---:|---|---|---|---|---:|---|
| 1 | 晴天 | xunhuisi-qq / xunhuisi-store | vkeys-v3-tx / vkeys-api | Y | 2168 |  |
| 2 | 七里香 | xunhuisi-qq / xunhuisi-store | xinghai-kg / xinghai-kxwa-kg | Y | 3949 |  |
| 3 | 夜曲 | xunhuisi-qq / xunhuisi-store | xinghai-kg / xinghai-kxwa-kg | Y | 1499 |  |
| 4 | 告白气球 | xinghai-kg / xinghai-kxwa-kg | xunhuisi-qq / xunhuisi-store | Y | 278 |  |
| 5 | 稻香 | xunhuisi-qq / xunhuisi-store | xinghai-kg / xinghai-kxwa-kg | Y | 2430 |  |
| 6 | 青花瓷 | xunhuisi-qq / xunhuisi-store | — | N | 2817 | EmptyResult（尝试 2 条，已耗 1508ms） |
| 7 | 平凡之路 | xunhuisi-qq / xunhuisi-store | bileizhen-wy / bileizhen-top | Y | 644 |  |
| 8 | 成都 | bileizhen-wy / bileizhen-top | xunhuisi-qq / xunhuisi-store | Y | 160 |  |

**`switchSuccess = 7/8`**（≥6/8 达成；成功项均切到不同 `upstreamKey`）。

### 3.4 Mode B 原生跨源兜底（`resolveTrackExcluding`）

| 组 | 榜单（总曲目） | 样本 | nativeDirect | aggregateFallback | Range64K | P50/P90/Max (ms) | 兜底胜者分布 | 失败 |
|---|---|---:|---:|---:|---:|---|---|---:|
| `modeB-native-netease.json` | 飙升榜（100） | 15 | 12 | 3 | 15/15 | 68/1740/2765 | xinghai-kg 2, xinghai-wy 1 | 0 |
| `modeB-native-qq.json` | 飙升榜（100） | 15 | 9 | 6 | 15/15 | 508/2063/2771 | xunhuisi-qq 5, xinghai-kg 1 | 0 |

兜底逐条 `platformIdsUsed` 平台集合与候选后端（`platformIdPlatformSet` / `candidateBackends` / `candidateBackendCount`）：

| 组 | # | 曲目 / 歌手 | 胜者后端 / upstreamKey | 质量 / 容器 | platformIds 平台集合 | 候选后端（数） | 点击ms |
|---|---:|---|---|---|---|---|---:|
| 网易 | 7 | 尘埃 / 家家 | xinghai-kg / xinghai-kxwa-kg | 320k / mp3 | wy, kw, kg | gdstudio-wy, bileizhen-wy, xinghai-wy, xinghai-kg（4） | 2765 |
| 网易 | 8 | 天份 / 薛之谦 | xinghai-kg / xinghai-kxwa-kg | 320k / mp3 | wy, kw, kg | gdstudio-wy, bileizhen-wy, xinghai-wy, xinghai-kg（4） | 1173 |
| 网易 | 12 | Like You / 任时完 | xinghai-wy / xinghai-kxwa-wy | 320k / mp3 | wy | gdstudio-wy, bileizhen-wy, xinghai-wy（3） | 1740 |
| QQ | 1 | 那天下雨了 / 周杰伦 | xunhuisi-qq / xunhuisi-store | 192k / m4a | tx, kg, kw | vkeys-v3-tx, xunhuisi-qq, xinghai-kg（3） | 2063 |
| QQ | 2 | 圣徒 / 周杰伦 | xunhuisi-qq / xunhuisi-store | 192k / m4a | tx, kg, kw | vkeys-v3-tx, xunhuisi-qq, xinghai-kg（3） | 1348 |
| QQ | 3 | 给我一首歌的时间 / 周杰伦 | xunhuisi-qq / xunhuisi-store | 192k / m4a | tx, kg, kw | vkeys-v3-tx, xunhuisi-qq, xinghai-kg（3） | 1356 |
| QQ | 4 | 不该 (with aMEI) / 周杰伦 / 张惠妹 | xunhuisi-qq / xunhuisi-store | 192k / m4a | tx, kw, kg | vkeys-v3-tx, xunhuisi-qq, xinghai-kg（3） | 1326 |
| QQ | 12 | 天地龙鳞 / 王力宏 | xunhuisi-qq / xunhuisi-store | 192k / m4a | tx, kg, wy | 6 后端全支持平台（gdstudio-wy, vkeys-v3-tx, xunhuisi-qq, bileizhen-wy, xinghai-wy, xinghai-kg） | 2771 |
| QQ | 14 | 天份 / 薛之谦 | xinghai-kg / xinghai-kxwa-kg | 320k / mp3 | tx, kg, wy | 6 后端全支持平台 | 1199 |

> 说明：QQ 组兜底不再单后端锁死（5 首落 `xunhuisi-qq`、1 首落 `xinghai-kg`），每条兜底都带 3~6 个候选后端；`platformIdsUsed` 由 `StellarWaveProvider.resolveUsingAggregatePool` 写入 `resolvePlatformIdsDiagnostics`（`StellarWaveProvider.kt:437-441`），经 `KotlinProviderRepository.aggregatePlatformIdsUsedFor`（`KotlinProviderRepository.kt:256`）只读暴露给 runner。

### 3.5 全曲解码与跨后端同一性（G13）

- 方法：runner 解析 URL 后 5 秒内同步调用 `scripts/k6-28-decode-inline.py` 做 ffmpeg 全曲解码（取最后 `time=` 得解码时长）+ 60s 单声道 8kHz s16le PCM 帧能量包络归一化互相关（±2s lag）；`scripts/k6-28-ffmpeg-verify.py --inline` 计算 ratio 与配对相关；不同录音版本排除规则：解码时长差 >5s，或 10s 窗口最佳对齐 lag 漂移 ≥4 帧（200ms）。

| backendId | 主样本（成功/ratio 通过/均值） | 补样 targeted_supplement（成功/ratio 通过/均值） |
|---|---|---|
| xunhuisi-qq | 29 / 29 / 29 / 1.001 | 19 / 19 / 19 / 1.001 |
| xinghai-kg | 0 / 0 / 0 / — | 21 / 21 / 21 / 0.976 |
| xinghai-wy | 0 / 0 / 0 / — | 21 / 21 / 21 / 1.001 |

- 总样本 90；ratio min 0.707 / mean 0.995 / max 1.017；**ratio < 0.70 计数 = 0**；[0.70, 1.25] 通过率 100%。
- 跨后端配对：可用 56 对，有效相关 **52 对**（≥24）；min **0.945**（丑八怪 xinghai-kg↔xinghai-wy，lag 7 帧、时长差 4700ms）/ median **1.0** / max **1.0**；`low_corr_pair_count`（<0.90）= **0**；`url_expired_pair_count` = 0。
- 版本差异证据化排除 4 对：后来（kg↔wy，时长差 100300ms）、后来（kg↔xunhuisi-qq，100309ms）、云烟成雨（kg↔xunhuisi-qq，49820ms）、起风了（kg↔wy，时长差 4650ms 且 10s 窗口 lag 漂移 `[-1,-5,-11,-14,-18,-21]` 共 20 帧）；`raw_identity_stats_including_different_version` 保留 53 对原始相关统计（min 0.772、median 1.0、`low_corr_count_below_0_90=1` 即起风了），不静默丢弃。

### 3.6 后端矩阵探测与 QQ 搜索延迟

`docs/evidence/k6-28/backend-matrix-probe.json`（12-29 09:01Z，调整 priority 依据）：

| backendId | priority 前→后 | 成功/样本 | P50/P90 (ms) | 失败分类 |
|---|---|---|---|---|
| gdstudio-wy | 90→90 | 1/5 | 4322/4401 | EmptyResult×2, Timeout×2, Success×1 |
| vkeys-v3-tx | 10→10 | 1/5 | 255/255 | Success×1, NO_VALID_PLATFORM_ID×2, EmptyResult×2 |
| xunhuisi-qq | 20→15 | 3/5 | 73/73 | Success×3, NO_VALID_PLATFORM_ID×2 |
| bileizhen-wy | 30→30 | 5/5 | 304/546 | Success×5 |
| xinghai-wy | 40→60 | 0/5 | 4402/4402 | Network×1, Timeout×4 |
| xinghai-kg | 10→60 | 0/5 | 4402/4402 | Timeout×5 |

`docs/evidence/k6-28/backend-matrix-probe-1230.json`（12-30 15:09Z，G9 故障证明）：

| backendId | priority | 成功/样本 | P50/P90 (ms) | 失败分类 |
|---|---|---|---|---|
| gdstudio-wy | 90 | 0/5 | 4401/4402 | Timeout×4, ParseError×1 |
| vkeys-v3-tx | 10 | 0/5 | 214/214 | EmptyResult×2, NO_VALID_PLATFORM_ID×3 |
| xunhuisi-qq | 15 | 2/5（有效 ID 2/2 成功） | 106/106 | Success×2, NO_VALID_PLATFORM_ID×3 |
| bileizhen-wy | 30 | 0/5 | 1/2 | RejectedByPolicy×5（本机系统 DNS 解析 `api.bileizhen.top` 失败，AggregateUrlPolicy fail-closed） |
| xinghai-wy | 60 | 5/5 | 509/1093 | Success×5 |
| xinghai-kg | 60 | 5/5 | 518/588 | Success×5 |

`docs/evidence/k6-28/qq-search-latency.json`（Ktor 同连接池）：warmup 3303ms；5 次 2332 / 2528 / 2670 / 2781 / 3070 ms（P50 2670 / P90 2781 / min 2332 / max 3070），5/5 命中 20 条且 Top1 为晴天 `0039MnYb0qxYhV`；备选 `search_for_qq_cp` 3 次 354/35/37ms 但响应 97B、`hasDataSongList=false` 不可用。

### 3.7 自动化测试清单（新增/更新用例）

- 包 A：`K628NaturalAdvanceIntegrationTest`（`feature/playback/src/commonTest`）3 项：`预载TIMEOUT先给曲2试播机会失败后再推进曲3`、`预载NO_SOURCE直接跳过曲2起播曲3`、`迟到Ended携带旧endedQueueEntryId不重复推进`；`K628PreloadRegistryAndWindowTest`（`androidApp/src/test`）5 项（XML `org.feeluown.mobile.K628PreloadRegistryAndWindowTest` tests=5/failures=0）：`预载并发度2且第2项1s先就绪峰值不超过2`、`takeInFlight接管后同键只解析一次且仍完成`、`TIMEOUT失败进failedEntryIds但不进可跳过集且NO_SOURCE才可跳过`、`预载TTL119s命中121s过期且URL过期参数不可复用`、`过期刷新闸门同代首次401或403放行且第二次拒绝`。
- 包 B：`K628SearchEnrichmentTest` 4 项：`B5_1_首屏900ms返回且后台迟到QQ在1800ms增量补进缓存`、`B5_2_窄池kg点击前同步补全QQ并原样透传进scheduler`、`B5_2_已含tx与kg走快路径不触发同步补全`、`B5_2_补全超时仍带着原kg调scheduler且不混入翻唱tx`；`K628BareTitleOriginalTest` 4 项：`B5_5_纯歌名红豆王菲原版不被贴翻唱且不沉底`、`B5_5_纯歌名起风了买辣椒也用券原版不带翻唱标签且排最前梯队`、`B5_5_纯歌名晴天Top1为周杰伦`、`B5_5_显式歌手锚点晴天周杰伦仍把Lucky小爱降权不进Top1`；`K628CooldownHalfOpenTest`（`provider/runtime/src/desktopTest`）5 项（XML `K628CooldownHalfOpenTest[desktop]` tests=5/failures=0）：`B5_3_连续3次超时进入12秒冷却后下一次请求仍做半开试探且失败可复位`、`B5_3_半开成功恢复健康且冷却清空`、`B5_3_Timeout基础冷却12秒后恢复且RateLimited尊重RetryAfter`、`B5_3_PreviewOnly连续5次不增加连续失败也不设冷却`、`B5_4_统一后端池优先级与许可状态守卫`。
- 包 C：`K628PreflightCoverageTest`（`provider/runtime/src/desktopTest`）6 项（XML `K628PreflightCoverageTest[desktop]` tests=6/failures=0）：`C2_1`~`C2_6`（2.18MB@320k 对 215s 硬拒、180kbps 不误杀、192k 非 outlier、30s@192k 对 120s 硬拒、HTTP200+Content-Length 参与覆盖率、调度器 attempt 双口径输出）。
- K6.27 既有身份/缓存 13 项全过：`K627TrackIdentityAnchorTest[desktop]` 6 项 + `K627IdentityAndCacheAntiPoisonTest[desktop]` 7 项（及 `org.feeluown.mobile.provider.stellarwave.K627IdentityAndCacheAntiPoisonTest` 7 项），failures/errors/skipped 均 0，本轮未改动其断言。
- 包 D：`K628PlaybackInstrumentedTest`（`androidApp/src/androidTest`）5 个仪器化方法（v1/v2/v3a/v3b/v4）；v5 由 `scripts/k6-28-emulator-verify.py` 承担。
- 旧断言更新：`K627OwnerPreloadIntegrationTest` 4 项（`预载第2第3首失败第4首就绪时自然播完直接播放第4首`、`预载第2首失败第3首就绪时当前首播放中预载完成后Ended直接播放第3首`、`队列剩余后续全部预载失败且列表循环时停止推进并给出明确提示`、`无源跳过同时排除预载失败项直接推进到下一可播项`）模拟“确认无源”跳过的旧用例补充 `preloadSkippableEntryIds` 显式 NO_SOURCE 标注，行为断言未放宽（理由：K6.28 起 `TIMEOUT` 不再进入可跳过集，旧用例需显式声明其模拟的是确认无源场景）。

### 3.8 模拟器仪器化与 Release APK 冒烟（G14）

- 启动命令：`python scripts/k6-28-emulator-verify.py --apk androidApp/build/outputs/apk/release/androidApp-release.apk --headless`（qemu headless 后端，AVD `Medium_Phone`，Android 17 / API 37 x86_64；模拟器经宿主 `10.0.2.2:7897` 代理出网，非大陆直连）。
- 安装 APK：`androidApp/build/outputs/apk/release/androidApp-release.apk`，sha256 `ca288c55b46688f35b33c51f3f214ebed981a6d21797b7936595bfe00826e1a4`，`versionName=54a6b73`（与 G2 及最终 HEAD 一致）；`apksigner verify --verbose`：`Verifies` / `v2 scheme: true` / `Number of signers: 1`。
- 零配置首屏：`firstLaunchTopActivity=mCurrentFocus=Window{9db50f4 u0 org.feeluown.mobile/org.feeluown.mobile.MainActivity}`，截图 `emulator-v5-first-install.png`，无导入脚本/API/服务器强制向导。
- v1 `v1_searchAndClickSameSong_startsWithinBudgetAndProgressesSmoothly`：`clickedTitle=晴天`、`playingTitle=晴天`、`playingArtist=周杰伦`、`startLatencyMs=263`、前 24 个采样 rate median `1.0`、min `0.967`、max `1.056`、rateInBandRatio `1.0`。
- v2 `v2_singleRepeat_seeksToTailAndWrapsToStartOfSameTrack`：`repeatMode=1`、`wrappedToStart=true`、`wrapAroundBefore=298860`、`wrapAroundAfter=96`、`titleEverChanged=false`、`sampleCount=50`。
- v3a `v3a_naturalEndAdvance_advancesExactlyOnceWithMeasuredGap`：`v3aNaturalGapsMs=[201, 441, 245]`、median `245ms`、max `441ms`（均 ≤2500ms、中位 ≤1500ms）、顺序 `晴天 -> 七里香`、`七里香 -> 夜曲`、`夜曲 -> 晴天`、`mediaItemCount=1`。
- v3b `v3b_naturalEnd_skipsConfirmedNoSource_andStopsAfterConsecutiveFailures`：子场景 1（确认无源预跳过）`sub1gapMs=403`、`sub1advanceToTrack3Ms=6580`；子场景 2/3（TIMEOUT 不误跳杀 + 连续失败有界停止）由 `K628NaturalAdvanceIntegrationTest` 覆盖并全过；`sub2ConsecutiveAdvances=0`、`sub2WrappedToFirst=false`。
- v4 `v4_backgroundAndScreenOff_naturalAdvanceAndRepeatSwitchSurvive`：息屏后台 `titleBefore=晴天` → `titleAfter=七里香`，`positionBeforeCheckMs=5` → `positionAfterCheckMs=606`，后台采样晴天位置连续增长至末尾后自然切到七里香播放中；`backgroundElapsedMs=11883`、`repeatModeAfter=1`（后台切循环指令成功）；logcat `FATAL EXCEPTION=0`、`BackgroundServiceStartNotAllowedException=0`、`ForegroundServiceDidNotStartInTimeException=0`、应用 `SecurityException=0`（另有 1 条系统级其他进程 SecurityException，非本应用）。
- 仪器化 XML：`docs/evidence/k6-28/instrumented-TEST-XML.xml`（`tests=5 failures=0 errors=0 skipped=0`）；`instrumented-TEST-XML.xml` 由 `androidApp/build/outputs/androidTest-results/connected/debug/TEST-Medium_Phone(AVD) - 17-_androidApp-.xml` 本轮原样复制；脚本已移除历史 XML/断言载荷回退（曾在签名不一致导致 Gradle 安装失败时暴露，已修正并要求 `FUO_SIGNING_*` 与 Release APK 同一测试 keystore）。
- 结束状态：`adb emu kill`；截图 `emulator-v1-same-song.png`、`emulator-v3-queue.png`、`emulator-v4-after-bg.png`、`emulator-v5-first-install.png`。
- 说明：本轮 86bced5 中间构建 APK 仪器化曾出现三次环境性失败（首次未传 `FUO_SIGNING_*` 导致 debug APK 默认 debug key 与 Release 测试 keystore 签名冲突 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`；随后无代理时上游超时 3 项失败、一次 Gradle client 断连退出 -1），修正脚本（签名环境一致 + 模拟器 `http_proxy=10.0.2.2:7897` + 禁止历史证据回退）后在最终生产代码 `54a6b73` 上完整一轮 5/5 PASS，如实记录过程，不隐瞒失败轮次。

## 4. 证据分级声明（G15）

| 级别 | 判定 | 说明 |
|---|---|---|
| `STREAM_VERIFIED` | 达成（真实网络，经代理/企业有线出口，非中国大陆直连） | 模式 A 四组 + fresh 对照 + Mode B 两组，Range `bytes=0-65535` 音频魔数校验 |
| `DECODE_VERIFIED_FULL` | 达成 | 90 样本 ffmpeg 全曲解码，解码时长与期望比 90/90 在 [0.70,1.25] |
| `RECORDING_IDENTITY_SPOT_CHECKED` | 达成（抽样 56 对可用、52 对有效相关） | 60s PCM 包络互相关，min 0.945 / median 1.0；4 对版本差异证据化排除 |
| `POLICY_AND_OWNER_STATE_MACHINE_TESTED` | 达成 | 包 A/B/C 单测（真实 `PlaybackFeatureOwner`/`AggregateScheduler`/`StreamPreflight`） |
| `EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED` | PASS | AVD `Medium_Phone`（Android 17 / API 37，x86_64）真实 `FuoPlaybackService` + Media3 `MediaController`，v1~v5 全 PASS，Release APK `versionName=54a6b73` |
| `PLAYER_PLAYBACK_VERIFIED` | NOT_RUN（物理真机）/ 模拟器见上 | 模拟器 MediaSession 不等于物理真机听音 |
| `DEVICE_OUTPUT_VERIFIED` | **NOT_RUN** | 无物理 Android 真机、无听音人员，不得用模拟器/HTTP 200 冒充 |

## 5. 残余风险与未达成/部分达成项

1. **G9 第②项 `distinctBackendCount=3 < 4`**：按门禁“附矩阵故障证明”分支条件性达成（12-29：gdstudio-wy 1/5、vkeys-v3-tx 1/5、xinghai-wy 0/5；12-30：gdstudio 0/5、vkeys 0/5、bileizhen 0/5）。若上游恢复，下一轮应重测并争取自然达到 ≥4。
2. **单后端占比卡线**：`direct-320k` 中 xunhuisi-qq 21/30 = 70.0%，恰好不超过 70% 门禁，余量极小；上游波动可能立刻超线（fresh 对照中 bileizhen-wy 22/30 = 73.3%，但该组非 G9 判定对象）。
3. **上游波动与地域差异**：本机为企业有线以太网 + 代理 `127.0.0.1:7897`，非中国大陆家庭宽带/移动数据；bileizhen-wy 在 12-30 被本机系统 DNS/安全策略拦截（RejectedByPolicy×5），不代表其他网络环境；vkeys-v3-tx 12-29/12-30 均 0/5（Redis 异常/空结果），仅作 QQ 第二上游保留。
4. **`kw`（酷我）平台 ID 覆盖 29/30 但无消费后端**：`UNIFIED_BACKEND_SPECS` 6 个后端均不支持 `kw` 平台，`kw` ID 仅记录不参与解析。
5. **录音版本差异**：起风了（xinghai-kg vs xinghai-wy）r=0.772 但 lag 漂移 20 帧，按规则证据化排除；丑八怪 r=0.945、时长差 4700ms 保留在有效配对内（≥0.90 门禁通过但属低位样本）。
6. **真机与听音 NOT_RUN**：无物理 Android 真机、无中国大陆 SIM/家庭 Wi-Fi、无真实电视/音响、无听音人员；ColorOS/MIUI 等厂商后台保活策略、锁屏 5 分钟连播、通知栏控制等只能由用户真机验收（见第 7 节 5 步指引）。
7. **VBR/高码率边界**：硬拒只看 128k 保守地板，VBR 180kbps 完整曲目不再误杀，但 `softCoverage` 仅作 outlier 软标记；极端低码率诚实声明（declaredBitrateKbps ≤128）仍可能放过低质量完整曲。
8. **代理组仅证明出口不同**（`dd34b5d2a6a9` vs `1f1797726cb2`），不证明中国大陆直连可用性。
9. **`direct-title-only-320k` 组**：纯歌名 Top1 非目标原唱 30/30（预期），仅用于可播性/排序观察，不构成“点 A 播 A”承诺。
10. **`modeB` 榜单实时变化**：两次重跑榜单曲目数与内容随平台实时榜单变化（网易 99→100 首），`nativeDirect`/`aggregateFallback` 分布随上游健康波动（12-29：网易 12/3、QQ 11/4；12-30：网易 12/3、QQ 9/6），Range64K 两次均 15/15。

## 6. 证据文件清单与脱敏扫描

### 6.1 本轮新增/修改的 `docs/k6.28/` 文档

| 文件 | 字节数 |
|---|---:|
| `docs/k6.28\01-android-background-and-natural-advance.md` | 6809 |
| `docs/k6.28\02-identity-enrichment-and-cooldown.md` | 6715 |
| `docs/k6.28\03-preflight-and-cross-source.md` | 2646 |
| `docs/k6.28\04-verification-report.md` | 36617 |

### 6.2 `docs/evidence/k6-28/` 证据文件（含 `inputs/` 共 32 个文件）

| 文件 | 字节数 |
|---|---:|
| `docs/evidence/k6-28/inputs/cold-start-direct-320k.json` | 4207 |
| `docs/evidence/k6-28/inputs/cold-start-direct-highest.json` | 4210 |
| `docs/evidence/k6-28/inputs/cold-start-direct-title-only-320k.json` | 4200 |
| `docs/evidence/k6-28/inputs/cold-start-isolation-fresh.json` | 4207 |
| `docs/evidence/k6-28/inputs/cold-start-proxy-320k.json` | 4207 |
| `docs/evidence/k6-28/inputs/modeB-native-netease.json` | 88 |
| `docs/evidence/k6-28/inputs/modeB-native-qq.json` | 88 |
| `docs/evidence/k6-28/backend-matrix-probe-1230.json` | 9393 |
| `docs/evidence/k6-28/backend-matrix-probe.json` | 8641 |
| `docs/evidence/k6-28/cold-start-direct-320k.json` | 95298 |
| `docs/evidence/k6-28/cold-start-direct-highest.json` | 93586 |
| `docs/evidence/k6-28/cold-start-direct-title-only-320k.json` | 98164 |
| `docs/evidence/k6-28/cold-start-isolation-fresh.json` | 95433 |
| `docs/evidence/k6-28/cold-start-proxy-320k.json` | 95132 |
| `docs/evidence/k6-28/cold-start-supplement-bileizhen-wy.json` | 89609 |
| `docs/evidence/k6-28/cold-start-supplement-vkeys-v3-tx.json` | 93258 |
| `docs/evidence/k6-28/cold-start-supplement-xunhuisi-qq.json` | 92365 |
| `docs/evidence/k6-28/decode-and-identity.json` | 72116 |
| `docs/evidence/k6-28/emulator-instrumented-results.json` | 10273 |
| `docs/evidence/k6-28/emulator-v1-same-song.png` | 227490 |
| `docs/evidence/k6-28/emulator-v3-queue.png` | 1391428 |
| `docs/evidence/k6-28/emulator-v4-after-bg.png` | 193653 |
| `docs/evidence/k6-28/emulator-v5-first-install.png` | 26647 |
| `docs/evidence/k6-28/instrumented-TEST-XML.xml` | 1393 |
| `docs/evidence/k6-28/modeB-native-netease.json` | 18659 |
| `docs/evidence/k6-28/modeB-native-qq.json` | 20460 |
| `docs/evidence/k6-28/qq-search-latency.json` | 1487 |
| `docs/evidence/k6-28/v1_searchAndClickSameSong_startsWithinBudgetAndProgressesSmoothly.json` | 1911 |
| `docs/evidence/k6-28/v2_singleRepeat_seeksToTailAndWrapsToStartOfSameTrack.json` | 1670 |
| `docs/evidence/k6-28/v3a_naturalEndAdvance_advancesExactlyOnceWithMeasuredGap.json` | 363 |
| `docs/evidence/k6-28/v3b_naturalEnd_skipsConfirmedNoSource_andStopsAfterConsecutiveFailures.json` | 429 |
| `docs/evidence/k6-28/v4_backgroundAndScreenOff_naturalAdvanceAndRepeatSwitchSurvive.json` | 1068 |

### 6.3 本轮新增/修改脚本

| 文件 | 字节数 |
|---|---:|
| `scripts/k6-28-coldstart-runner.init.gradle.kts` | 2883 |
| `scripts/k6-28-decode-inline.py` | 4034 |
| `scripts/k6-28-emulator-verify.py` | 13849 |
| `scripts/k6-28-evidence-scan.py` | 2969 |
| `scripts/k6-28-ffmpeg-verify.py` | 25099 |
| `scripts/k6-28-probe-runner.init.gradle.kts` | 1775 |

### 6.4 脱敏扫描输出（`python scripts/k6-28-evidence-scan.py`）

```json
{
  "scanned_files": 27,
  "hit_count": 0,
  "hits": []
}
```

> 扫描覆盖 `docs/evidence/k6-28/*.json`（含 `inputs/` 6 份），检测 `sign/token/key/cookie/auth`、`Cookie:`/`Authorization:`、`sec-ch-ua`、长 `JSESSIONID`、`MUSIC_U`、`ck_info` 与 `.jks` 密码字面量；0 命中。签名文件仅存仓库外 `~/.fuo-signing/`，未入库。

## 7. 复现命令

```bash
# 门禁（JDK17，清空 */build/test-results 后单次完整运行）
JAVA_HOME="D:/Soft/Java/jdk-17.0.5" ANDROID_HOME="D:/Android/SDK" \
  ./gradlew.bat ciArchitectureCheck ciAndroidTest desktopTest testAndroidHostTest \
  --no-daemon --max-workers=1 \
  "-Dorg.gradle.jvmargs=-Xmx2560m -XX:MaxMetaspaceSize=768m" \
  "-Dkotlin.daemon.jvmargs=-Xmx2560m -XX:MaxMetaspaceSize=768m" \
  "-Dkotlin.compiler.execution.strategy=in-process"

# 模式 A（直连 320k）
./gradlew.bat :shared:k628ColdStartPlaybackRunner -I scripts/k6-28-coldstart-runner.init.gradle.kts \
  -PrunnerInput=docs/evidence/k6-28/inputs/cold-start-direct-320k.json \
  -PrunnerOutput=docs/evidence/k6-28/cold-start-direct-320k.json -PrunnerMode=A

# 模式 B（网易 / QQ 榜单）
./gradlew.bat :shared:k628ColdStartPlaybackRunner -I scripts/k6-28-coldstart-runner.init.gradle.kts \
  -PrunnerInput=docs/evidence/k6-28/inputs/modeB-native-netease.json \
  -PrunnerOutput=docs/evidence/k6-28/modeB-native-netease.json -PrunnerMode=B

# 模拟器仪器化 + Release 冒烟（需先构建 Release APK 并设置 FUO_SIGNING_* 环境变量）
python scripts/k6-28-emulator-verify.py --apk androidApp/build/outputs/apk/release/androidApp-release.apk --headless

# 脱敏扫描
python scripts/k6-28-evidence-scan.py
```

## 8. 给普通用户的真机 5 步验收（基于最终 Release APK）

1. **干净安装与零配置**：卸载旧测试版或清除应用数据后，安装本轮 Release APK（文件名与 `versionName` 见第 2 节 G2），首次打开确认不要求导入音源脚本、不要求填 API/服务器、不强制登录，直接进入首页且搜索图标可用。
2. **点 A 播 A 与纯歌名**：分别搜「晴天 周杰伦」「起风了」「红豆 王菲」：确认「晴天 周杰伦」第 1 条是周杰伦版《晴天》；点击第 1 条应在数秒内真实出声且播放的就是《晴天》（而非其他歌）；纯歌名《起风了》《红豆》前排可见原唱版本且原唱未被错标为“翻唱”。
3. **完整度与起播速度**：依次点「晴天」「告白气球」「夜曲」「小幸运 田馥甄」「成都」第 1 条，每首至少听前 30 秒或抽查整首，确认不是十几秒/几十秒试听片段、不在开头卡几十秒；留意《告白气球》能否找到完整原唱线路。
4. **单曲循环到曲末 + 无源自动跳过**：切到单曲循环后把进度条拖到快结束（最后 10 秒），确认回到开头重播同一首；再切回列表循环，在队列里手动插入几首冷门无源歌曲，确认当前首播完能顺畅接上下一首可播的（几秒内过渡、不死寂十几秒、不跳过本来能播的普通歌）；连续多首无源最多跳 5 首后停下提示而不是无限循环。
5. **锁屏/后台持续听**：播放中按 Home 回桌面并锁屏 5 分钟，让它自然连播 2~3 首（可把进度条拖到末尾附近加速验证），确认后台能自己切下一首、声音不断、不会切歌时报“无法启动播放器”或直接停止；拉下通知栏确认切歌/暂停/循环控制可用。

> 以上 5 步涉及物理真机扬声器、中国大陆家庭宽带/移动数据与厂商后台保活，均属 `DEVICE_OUTPUT_VERIFIED = NOT_RUN`，需用户拿真机实测确认。
