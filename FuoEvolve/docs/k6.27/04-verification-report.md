# K6.27 验证报告（包 D）

> 本文档为 K6.27 包 D 的实测汇总。所有数字均来自仓库内 `docs/evidence/k6-27/`、`build/k6-27-logs/` 与 Gradle XML 原始产物；**未达标项如实列出，不放宽口径**。
> 证据等级红线：搜索命中 ≠ 可播；HTTP 200 ≠ 可播；Range 64KB 魔数通过 ≠ 完整曲目；模拟器 MediaSession 推进 ≠ 真机物理扬声器听音。

## 1. 证据文件索引

| 文件 | 大小（字节） | 内容 |
|---|---:|---|
| `docs/evidence/k6-27/cold-start-direct-320k.json` | 56145 | 模式 A 直连 320k 30 首（严格原唱、Range 64KB、延迟、后端分布） |
| `docs/evidence/k6-27/cold-start-direct-highest.json` | 55157 | 模式 A 直连 highest 30 首（音质分布与原唱命中） |
| `docs/evidence/k6-27/cold-start-direct-title-only-320k.json` | 55637 | 模式 A 直连纯歌名 320k 30 首 |
| `docs/evidence/k6-27/cold-start-proxy-320k.json` | 55997 | 模式 A 经 `127.0.0.1:7897` 代理 320k 30 首 |
| `docs/evidence/k6-27/modeB-native-netease.json` | 13870 | 模式 B 网易云真实飙升榜 15 首原生 `MusicTrack` |
| `docs/evidence/k6-27/modeB-native-qq.json` | 14030 | 模式 B QQ 音乐真实飙升榜 15 首原生 `MusicTrack` |
| `docs/evidence/k6-27/emulator-playback.json` | 5725 | 模拟器 ExoPlayer + MediaSession V1~V4 实测 |
| `docs/evidence/k6-27/decode-and-identity.json` | 27458 | ffmpeg 全曲解码 + 跨后端 60s PCM 包络互相关 |
| `docs/evidence/k6-27/xunhuisi-diagnose.json` | 3485 | 包 A2 `xunhuisi-qq` 低频只读诊断（4 个真实 QQ mid） |
| `docs/evidence/k6-27/emulator-v1-playing.png` | 228176 | V1 起播截图 |
| `docs/evidence/k6-27/emulator-v3-queue.png` | 82498 | V3 队列连播截图 |
| `docs/evidence/k6-27/emulator-v4-cold-start.png` | 220416 | V4 清除数据后首屏截图 |
| `docs/evidence/k6-27/inputs/` | — | 4 组模式 A 30 首输入与 2 组模式 B 输入 JSON 副本（无平台 ID 预填） |

### 03 文档索引关系
`docs/k6.27/03-single-mediaitem-playback-architecture.md` 为计划书 D4 指定文件名，由包 C 阶段产出的 `03-single-timeline-preflight-and-cross-source.md` 复制并补充第 5 节架构决策索引而成；后者保留原样以便对照包 C 提交记录。两份文件内容一致部分不重复计入新架构决策。

## 2. 模式 A 盲取 Top1 四组实测（直连与代理分开）

所有四组均显式 `AggregateUrlPolicy.installDnsResolver(...)`，`dns_resolver_installed=true`，每首间隔 3000ms，输入 JSON 仅含 `query`/`expectedDurationMs`，**不预填 `platformIds`**。`top1IsOriginal` 严格复用生产 `TrackIdentityAnchor.match(...).isIdentityMatch`，并加 providerTags 排除与 Top1 自身元数据时长容差 `<= maxOf(5_000L, expectedDurationMs * 4 / 100)`。

| 组别 | proxy_used | 严格原唱 | Top1 翻唱 tag | Range64K 通过 | 冷解析 P50 / P90 / Max (ms) | `previewOrPartialRejectedTotal` | 胜者后端分布 |
|---|---|---:|---:|---:|---|---:|---|
| `cold-start-direct-320k.json` | false | **28/30** | 0 | **24/30** | 319 / 380 / 609 | 2 | `bileizhen-wy:22, xunhuisi-qq:1, gdstudio-wy:1` |
| `cold-start-direct-highest.json` | false | 27/30 | 0 | 24/30 | 233 / 322 / 761 | 0 | `bileizhen-wy:21, xunhuisi-qq:3` |
| `cold-start-direct-title-only-320k.json` | false | 25/30 | 0 | 24/30 | 247 / 398 / 721 | 2 | `bileizhen-wy:23, gdstudio-wy:1` |
| `cold-start-proxy-320k.json` | **true** | **28/30** | 0 | **24/30** | 311 / 402 / 870 | 2 | `bileizhen-wy:23, xunhuisi-qq:1` |

**Go 门禁对照（第 7 节）**：直连 320k 组严格原唱 28/30（门禁要求 ≥29/30）**未达成**；Range64K 24/30（门禁要求 ≥29/30）**未达成**；`tracks.first()` 带翻唱 tag 次数 = 0 **达成**；P50 319ms ≤3.5s、P90 380ms ≤8s **达成**。

### 未达严格原唱逐条明细
- 直连 320k / 代理 320k 相同 2 条：
  - `#19 后来 刘若英`：Top1 `后来 / 刘若英`，`top1DurationMs=341400` vs `expectedDurationMs=300000`，`durationConflict=true`（341s 与 300s 两个发行版本差异，非翻唱）。
  - `#25 漠河舞厅 柳爽`：Top1 `漠河舞厅 / 柳爽`，`top1DurationMs=334240` vs `expectedDurationMs=293000`，`durationConflict=true`（两个发行版本差异）。
- 直连 highest 额外 1 条：`#24 云烟成雨 房东的猫`，Top1 `云烟成雨 (DJ 阿若版) / 房东的猫`，`190000` vs `240000`，`durationConflict=true`（DJ 改编版）。
- 直连纯歌名额外 3 条：`#22 小幸运` Top1 `白静晨`、`#23 起风了` Top1 `周深`、`#27 红豆` Top1 `方大同`（均为 `cover=true`，纯歌名无歌手约束导致翻唱排 Top1；这恰说明包 B 身份门禁在生产歌手锚点存在时有效、无歌手锚点时仍需歌手词）。

### 6 条冷解析失败明细（直连 320k，其余组结构相同）
`#1 晴天`、`#2 七里香`、`#4 告白气球`、`#22 小幸运`：`Timeout:总预算 8000ms 内无可用线路`；`#3 夜曲`、`#6 青花瓷`：`Timeout:全部可用后端处于失败冷却中`。前 6 首周杰伦 QQ 独占曲集中失败，体现上游冷启动风控与失败冷却叠加，是本轮最显著的残余瓶颈。其中 `#4 告白气球` 出现 2 次 `PreviewOnly` 残曲拦截（包 A 门禁生效，未误发残曲，也未冷却后端）。

### 音质分布
- 直连 320k / 代理 320k：`320k:23, 192k:1`（24 条成功线路）。
- 直连 highest：`flac:21, 192k:3`（24 条成功线路）；highest 档 21/24 命中 flac，但受 QQ 独占曲失败影响，未见无损覆盖全部 30 首。

## 3. 模式 B（真实原生榜单曲目跨源兜底）修正前后口径

**旧口径（K6.26，已废弃）**：从 `repo.searchAll(query, nativeSource).tracks.firstOrNull()` 取「原生 track」，再把 `NO_SEARCH_RESULT` 的搜索失败计入解析失败——实际测的是原生公开关键词搜索风控，不是原生曲目跨源兜底。

**本轮修正后口径**：新建 `K627ColdStartPlaybackJvmRunner.kt` 的 Mode B，通过 `repo.loadFeaturePage(ProviderFeature(id="netease_toplists"/"qqmusic_toplists", ...), 0, 40)` 读取真实榜单入口，选取真实「飙升榜」（各 100 首）后调 `repo.playlistTracks(playlist)` 取前 15 首，得到带真实原生 `source`/`id` 的 `MusicTrack`；对每条直接 `repo.resolveTrackExcluding(track, emptySet())`，并对 `payload.url` 做 Range `bytes=0-65535` 魔数核验；**全程不预填聚合源跨平台 `platformIds`，不把搜索失败计入解析失败**。

| 组别 | 真实榜单 | 样本数 | 实际调用 `resolveTrackExcluding` | `nativeDirect` | `aggregateFallback` | Range64K | P50 / P90 / Max (ms) | 胜者分布 |
|---|---|---:|---:|---:|---:|---:|---|---|
| `modeB-native-netease.json` | 网易云飙升榜（100 首取 15） | 15 | 15 | 13/15 | 2/15 | 15/15 | 67 / 615 / 1130 | `native-direct:13, bileizhen-wy:2` |
| `modeB-native-qq.json` | QQ 飙升榜（100 首取 15） | 15 | 15 | 9/15 | 6/15 | 15/15 | 495 / 960 / 1287 | `native-direct:9, xunhuisi-qq:6` |

两组 `resolveNullCount=0`，无失败样本（无原生 resolve 失败 / 补全失败 / 池子全败）。`nativeDirect` 判定依据：返回 `backendId` 为空或属原生 provider 且 `payloadSource == source`；`aggregateFallback` 为 `backendId` 命中 6 后端之一。C3 跨平台补全对 QQ 榜单 6 条兜底样本最终仍由 `xunhuisi-qq` 胜出，说明 VIP 曲目的跨平台可替代线路仍偏少，`backendUsage` 未如预期分散到酷狗/网易后端。

## 4. 全曲 ffmpeg 解码与跨后端录音同一性

`scripts/k6-27-ffmpeg-verify.py`：`ffmpeg -v info -nostats -i <url> -f null -` 全曲解码，解析最后 `time=` 得解码时长、stderr 提取编码/采样率/声道，算 `decodedDurationMs / expectedDurationMs`；60s 单声道 8kHz s16le PCM 的 50ms RMS 包络归一化互相关（±2s lag 对齐）。

| backendId | 主样本 / 解码成功 / Ratio∈[0.70,1.25] / 平均比 | 定向补样 / 解码成功 / Ratio∈[0.70,1.25] / 平均比 |
|---|---|---|
| `bileizhen-wy` | 8 / 8 / 8 / 1.001 | 0 / 0 / 0 / — |
| `gdstudio-wy` | 1 / 1 / 1 / 1.000 | 8 / 8 / 8 / 1.001 |
| `xunhuisi-qq` | 3 / 3 / 3 / 1.001 | 8 / 8 / 8 / 1.001 |

合计 28 个样本全部 `exit_code=0`，**时长比 <0.70 或 >1.25 样本数 = 0**；`sampleSource` 已区分 `main` 与 `targeted_supplement`。

跨后端配对总数 24，有效相关 22：**min=0.987, median=1.0, max=1.0，`low_corr_pair_count=0`**。剩余 2 组无相关值配对均为《平凡之路》`bileizhen-wy`↔`gdstudio-wy` / `xunhuisi-qq`，记录 `PCM_TOO_SHORT_URL_EXPIRED`、`url_expired=true`、`low_corr=false`：网易云 CDN 签名 URL 短 TTL，在采集与 PCM 拉取间隔内到期，属采集时序失效而非录音内容低相关，已单列、不混入「内容低相关」。本轮无需因低相关降权任何后端。

## 5. 模拟器真实 ExoPlayer + MediaSession 验证

- 启动镜像：`D:/Android/SDK/emulator/emulator.exe -avd Medium_Phone -no-snapshot-save -no-boot-anim -gpu swiftshader_indirect`（不加 `-no-audio`，保留音频 HAL；首次 `-no-window` 启动因 ADBKeyboard receiver 未注册改带窗口重启）。
- 设备：`sdk_gphone16k_x86_64`，Android 17；中文输入通过 ADBKeyboard `ADB_INPUT_B64`；点击坐标全部从 `uiautomator dump` bounds 解析，无魔法坐标。
- APK：`androidApp/build/outputs/apk/release/androidApp-release.apk`，`adb install -r` Success，`versionName=faa1a26`。

| 项 | 结论 | 关键实测 |
|---|---|---|
| V1 起播与持续推进 | PASS | 点击首条可播《七里香》，session `七里香, 周杰伦, 七里香`；8.8s 进入 PLAYING；6 次 4s `positionDeltasMs=[3003,2998,2999,3001,6019,3000]`、均值 `3503ms`、20s 后仍 PLAYING |
| V2 单曲循环不切歌 | PASS | `modeSequence=["全部循环","单曲循环"]`，4 次采样 16s 内 title 唯一 `七里香, 周杰伦, 七里香`，无 BUFFERING/ERROR 卡死 |
| V3 队列自动连播 | PASS | `MEDIA_NEXT` + 自然过渡，titles `七里香`→`青花瓷`→`花海`→`搁浅`，session title 与播放状态一致、无错位或卡死 |
| V4 零配置启动 | PASS | `pm clear` 后首屏无强制导入音源/API/服务器向导，直接搜索可用 |

截图：`emulator-v4-cold-start.png`、`emulator-v1-playing.png`、`emulator-v3-queue.png`。验证结束已 `adb emu kill`，`adb devices` 为空。

**`EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED = PASS`**
**`DEVICE_OUTPUT_VERIFIED = NOT_RUN`**（模拟器未验证真实物理扬声器外放听音，未做中国大陆家庭 Wi-Fi / 移动数据真机测试；严禁因模拟器通过而改 PASS）。

## 6. 全量门禁、iOS 跨端编译与 APK

- 全量门禁（`pkgD4-gate3.log`）：清空代理环境变量后执行 `ciArchitectureCheck ciAndroidTest desktopTest testAndroidHostTest`，`BUILD SUCCESSFUL in 6m 47s`，613 actionable tasks（101 executed, 512 up-to-date）。
- `--rerun-tasks` 完整重跑（`pkgD4-gate4.log`）在 90 分钟 `timeout` 到期时 Gradle daemon 被终止；随后对 `UP-TO-DATE` 任务做定向 `--rerun-tasks` 补齐（`pkgD4-gate5-targeted.log`），使本轮 XML 覆盖完整。
- XML 统计（以 `build/k6-27-gate-start.txt` 记录的 2026-12-29T03:05:16Z 为起点，按 mtime 过滤）：总 XML 731 个，排除历史 XML 19 个（`desktopRuntime/build` 18 个 + `desktopApp/build` 1 个，均需 JDK 25，本轮 `NOT_RUN`），本轮 712 suites / 4220 tests / **0 failures / 0 errors / 0 skipped**（`UP-TO-DATE` 任务由 `pkgD4-gate5-targeted.log` 定向 `--rerun-tasks` 补齐本轮 XML）。
- `desktopRuntime:test` / `desktopApp:test`：**NOT_RUN**（本机 JDK 17，这两个桌面测试任务需 JDK 25）。
- iOS 跨端测试编译（`pkgD4-ios-compile3.log`）：`:provider:stellarwave:compileTestKotlinIosSimulatorArm64`、`:core:model:compileTestKotlinIosSimulatorArm64`、`:feature:playback:compileTestKotlinIosSimulatorArm64` 全部执行，`IOS_COMPILE_EXIT=0`，BUILD SUCCESSFUL in 57s。修复了 `Throwable.initCause`、`System.nanoTime()`、`putIfAbsent` 三处 Kotlin/Native 不兼容调用。
- APK：Debug + Release 均构建成功，详见汇报第 2 项的字节数、SHA-256、`aapt2 dump badging`、`apksigner verify --verbose` 与 `git diff` 一致性证明。

## 7. 证据分级与残余风险

| 证据等级 | 状态 | 依据 |
|---|---|---|
| `STREAM_VERIFIED` | 达成 | 4 组模式 A + 2 组模式 B Range 64KB 音频魔数核验 |
| `DECODE_VERIFIED_FULL` | 达成 | 28 样本 ffmpeg 全曲解码、ratio 全在 `[0.70,1.25]` |
| `RECORDING_IDENTITY_SPOT_CHECKED` | 达成 | 24 组配对有效 22 组相关 0.987~1.000，低相关 0，2 组 URL 到期已单列并查明原因 |
| `POLICY_AND_OWNER_STATE_MACHINE_TESTED` | 达成 | 包 A/B/C 单测与全量 XML 0 失败 |
| `PLAYER_FAKE_ENGINE` | 达成 | `K627OwnerPreloadIntegrationTest` 4 项真实 `PlaybackFeatureOwner` + fake engine |
| `EMULATOR_MEDIA_SESSION_PLAYBACK_VERIFIED` | PASS | `emulator-playback.json` V1~V4 + 3 张截图 |
| `DEVICE_OUTPUT_VERIFIED` | **NOT_RUN** | 无真机物理扬声器与大陆真实网络听音 |

### 残余风险（如实列出）
1. **盲取 Top1 严格原唱 28/30、Range64K 24/30 未达 Go 门禁**：前 6 首周杰伦 QQ 独占曲在冷启动下面临上游风控与失败冷却，6 条解析失败；另 2 条为《后来》《漠河舞厅》不同发行版本时长差异（非翻唱），被严格时长容差判为非原唱。
2. **单 MediaItem 切歌观感**：切下一首统一由 Owner 发起新 `playPlan` 并消费预载结果，本地 prepare 间隔观感未在真机测量；模拟器 V3 仅验证状态一致性。
3. **C3 跨平台补全误绑概率**：对标题/歌手别名不完美（DJ 版、括号别名、多版本）的原生 VIP 曲目，≤1s 快速补全仍有误绑风险；本轮 Mode B QQ 榜单 6 条兜底仍全部由 `xunhuisi-qq` 胜出，未实现跨平台分散。
4. **highest 无损命中率**：24/30 成功线路中 flac 21 条，其余 3 条降级 192k；另 6 条完全失败。
5. **模拟器与真机差异**：Android 11+/ColorOS 后台保活、通知栏、蓝牙/外放音频路由未验证；`DEVICE_OUTPUT_VERIFIED = NOT_RUN`。
6. **版权与来源许可**：A/B/C 计数与 `licenseStatus` 保持历史口径（A=0），本轮未引入新合规授权曲库；聚合上游仍为第三方公开接口，条款未核实。

### 脱敏扫描
`python scripts/k6-27-evidence-scan.py` 扫描 `docs/evidence/k6-27/*.json` 共 9 个文件，`hit_count = 0`（无 `?sign=`/`token=`/`key=`/`cookie=`/`auth=` 长串、`Cookie:`/`Authorization:`、签名材料）。含 URL 的临时输入仅存 `build/k6-27-media-tmp/`，未入库。

## 8. 给普通用户的 5 步安卓真机验收步骤

1. 安装本轮 Release APK，零配置启动：不导入脚本、不配 API、不找服务器，首屏直接可用。
2. 搜索 `晴天 周杰伦`，确认第 1 条是周杰伦原唱并点击，计时听完整首（特别注意《告白气球》是否完整播完而不是几十秒就切走；《遇见》《后来》《云烟成雨》第 1 条是不是干净原版而非船长直播版或翻唱）。
3. 搜索 `夜曲` / `孤勇者` / `起风了` / `成都`，验证播完自动顺畅播下一首。
4. 切到单曲循环，验证不串歌、不长时间缓冲或报错。
5. 队列混入冷门无源曲，验证播完顺畅跳过且不卡当前首、连续无源最多跳 5 首停住。

**最终结论**：工程与模拟器层 **GO / 有条件 GO**，真实原唱命中与 Range 通过率两项未达 Go 门禁；`DEVICE_OUTPUT_VERIFIED = NOT_RUN`，真机物理出声与大陆真实网络听感仍待用户真机完成最终验收。
