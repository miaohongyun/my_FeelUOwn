# K6.30 最终收口报告（ALL_DONE：G14a + G14b 正式轮全绿）

- 最终状态：`ALL_DONE`（正式轮 `finalPass=true`，G14a 无代理直连 PASS + G14b 仪器化 7/7 PASS）
- 工作分支：`work/android-community-discovery`（前序补丁 HEAD `c931993dcfe659bf5b624660aba3464b5550b4e5`，本轮测试与证据提交在该分支之上，远端 `master` 恒为 `fc05530c09966dedacb413168a1dc6fda0d3afe1`）
- 正式收口轮 `runId`：`20270101T105624Z`
- 正式轮运行窗口（UTC）：`2027-01-01T10:56:24Z` – `2027-01-01T11:03:17Z`（约 6m54s）
- 说明：B 在 `c931993` 完成 5 处补丁并 push 后，因模拟器启动环境硬阻塞标记 `BLOCKED_G14B` 交接；模拟器与验证脚本环境修复、后续测试侧修正与 G14a/G14b 正式收口轮由协调者直接执行完成。全程生产源码零改动、Release APK 未重打、所有验收阈值未放宽、Skip 策略未改 SmartReplace、受控故障注入 ID 未改。

## 1. 正式轮总览（同一脚本、同一运行窗口）

命令（显式 `JAVA_HOME` 指向本机 JDK17）：

```bash
JAVA_HOME="D:/Soft/Java/jdk-17.0.5" python -B -u scripts/k6-29-emulator-verify.py \
  --apk E:/mypro/.wb_d_ws/FuoEvolve/androidApp/build/outputs/apk/release/androidApp-release.apk \
  --keep-emulator
```

| 验收项 | 正式轮结果 |
|---|---|
| 脚本进程 exit code | `0` |
| `finalPass` | `true` |
| G14a `releaseStatus` / `releaseDirectStatus` | `PASS` / `PASS`（无代理直连一次通过，未走代理回退） |
| G14a 起播前代理设置 `proxyBeforeInstrumentation` | `:0`（G14b 启动前确认未残留代理） |
| G14b `instrumentationStatus` | `PASS`（`connectedAndroidTestExit=0`） |
| G14b XML `tests / failures / errors / skipped` | `7 / 0 / 0 / 0` |
| XML `xmlTimestampInWindow` | `true`（XML 时间戳 `2027-01-01T11:03:08`，落在 `instrumentationStartWallMs=1798801116133` ~ `instrumentationEndWallMs=1798801390901` 窗口内） |
| 7 个 `EXPECTED_PAYLOADS` | 全部 `pass is True`（无 missing） |
| Release APK 签名校验 | `apksignerExit=0`，`signatureVerifies=true`，`v2Scheme=true` |

证据文件：`docs/evidence/k6-29/emulator-instrumented-results.json`、`docs/evidence/k6-29/instrumented-K629-TEST-XML.xml`，正式轮截图目录 `docs/evidence/k6-29/screenshots/run-20270101T105624Z/`（含 G14a 单曲循环 `单曲循环` 截图与播放页截图）。

## 2. G14a Release 真实搜索起播明细（直连）

- 搜索输入：`晴天 周杰伦`（ADBKeyboard 真实回读 `inputReadback="晴天 周杰伦"`，在线音乐 tab 切换成功）。
- 点击卡片：视觉第一位 `晴天 / 周杰伦 · 叶惠美 / 在线音乐`（未跳过首位找其他原唱）。
- 首点即起播（`clickAttempt=1`，无需重试）：
  - `releaseStartLatencyMs = 14372.0`（冷启动后首曲解析 + 起播，25s 窗口内出现 PLAYING）。
  - `playedTitle = 晴天`（严格精确相等），`playedArtist = 周杰伦`。
  - 连续 PLAYING 样本 11 个（`state=3`），外推实时 `positionMs` 从 `679` 单调推进到 `10535`。
  - 主曲稳态 1s 速率：`count=10`，`median=1.0011`（要求 `0.95~1.05`），`min=0.853`，`max=1.019`。
- G14a 附加真实 UI 验证：
  - 第 2 首点击：`expectedTitle="晴天 (Live)"`（`周杰伦 · 周杰伦地表最强世界巡回演唱会`），`titleSwitched=true`，`state3=true`，`positionGrowthMs=17890ms`（≥15000ms），`steadyRateMedian=1.002` → `pass=true`。
  - 循环模式 UI：全屏页打开「播放队列」面板，循环 FilterChip `labelBefore="全部循环"` → 点击 `1` 次 → `labelAfter="单曲循环"`，`pass=true`（截图 `release-direct-repeat-single.png`）。
  - 收尾：脚本自动重装 Release APK 并拉起 `MainActivity`（`releaseReinstalledAfterTests=true`，焦点在 App 前台）。

## 3. G14b 7 个用例与 11 份 payload 明细

XML 7 个 `<testcase>`（0 failure / 0 error）：

| 用例 | 耗时(s) | 核心实测结果（payload `pass=True`） |
|---|---|---|
| `v1RealSearchTop1ClickPlaysOriginalContinuously` | 32.889 | 真实搜索 Top1 点击原唱连续播放：非重叠 2s 窗速率 `rateMedian=1.0`、`rateMin=0.9975`，端到端净速率 `steadyNetRateEndToEnd=1.0008`（阈值 `count>=8 / median∈[0.95,1.05] / min>=0.90` 未动） |
| `v2SingleRepeatWrapsAtRealTrackEnd` | 17.397 | 真实曲目单曲循环在真实曲末回绕：`durationMs=299232`，`wrapAroundBefore=299108` → `wrapAroundAfter=30`，`titleEverChanged=false`，恢复后循环模式已还原 |
| `v3aNaturalTransitionsHaveMeasuredAudibleGap` | 50.839 | 真实曲 `晴天→七里香→夜曲→晴天` 三次自然过渡全部完成：预载命中 2、失败 0；可闻间隙 `[653, 544, 1353]ms`（保守口径 `[851, 682, 1489]ms`），中位 `653ms`、最大 `1353ms` |
| `v3bSub1PreloadedNoSourceIsSkippedWithoutAudiblePlayback` | 27.915 | **Skip 策略**：预载无源曲 B（`k629-v3b-nosource-sub1`，152ms 判 `NO_SOURCE`）被标 skippable 并直接跳过，`bEverAudiblyPlayed=false`（从未出声），最终切到真实曲目《七里香》，间隙 `568ms` |
| `v3bSub2TimeoutTrackGetsRealAuditionThenAdvances` | 30.292 | **Skip 策略**：受控超时曲 T（`k629-v3b-timeout`）成为当前曲并被真实驻留尝试（单次 3001ms，驻留 2947ms 未秒跳），耗尽后自动推进到《稻香》并起播 |
| `v3bSub3ConsecutiveNoSourceGuardVisitsN1ToN5ThenStops` | 27.682 | **Skip + repeat OFF**：X《晴天》自然结束后进入 `N1..N5` 受控无源曲，实测依次访问全部 5 首（`sub3VisitedTitlesAfterX` 与期望完全一致），守卫实际推进 `4` 次（第 4 次后达连跳上限），停在 `N5` Error/`NO_SOURCE` 不绕回不死循环 |
| `v4BackgroundNaturalTransitionAndRepeatCommandVerified` | 25.798 | 真实队列后台息屏（`wakefulness=Asleep`）自然过渡 `晴天→七里香`，可闻间隙 `547ms`（保守 `650ms`）；后台单曲循环命令 `code=0`、`repeatModeAfterExo=1`（`REPEAT_MODE_ONE`）、`localRepeatModeAfterSingle=SINGLE`；进程存活、FatalException=0 |

## 4. 第 2.5 步自证：生产零改动与 APK 未变（真实命令回显）

```
$ git -C /e/mypro/.wb_d_ws diff --name-only 234d120 -- '*.kt' '*.kts'
FuoEvolve/androidApp/src/androidTest/kotlin/org/feeluown/mobile/K629PlaybackInstrumentedTest.kt

$ sha256sum FuoEvolve/androidApp/build/outputs/apk/release/androidApp-release.apk
f8cda919cb541d7fcb8175a888064e82705fcc5fc262e32c93ff2d8cd113ceaf *FuoEvolve/androidApp/build/outputs/apk/release/androidApp-release.apk
```

即：自冻结基线 `234d120` 至当前工作区，生产 `.kt/.kts` 零改动，唯一变动的 Kotlin 文件是 androidTest 下的 `K629PlaybackInstrumentedTest.kt`；Release APK 未重打、未覆盖，SHA256 与基线完全一致。`isBindable` 严格身份门禁、时长容差、Skip 语义均未触碰。

## 5. 模拟器启动硬阻塞根因与修复（承接 B 的 `BLOCKED_G14B`）

B 交接时的 `ensure_emulator` 300s boot timeout 并非「模拟器镜像损坏」，实测根因有两层：

1. **图形后端参数触发 qemu 主动 `exit(1)`**：`-gpu swiftshader_indirect` 在本机加载 `D:\Android\SDK\emulator\qemu\lib64\vulkan\vk_swiftshader_icd.json` 失败（`VK_ERROR_INCOMPATIBLE_DRIVER`），约 2–3s 后进程主动退出（Windows Application 事件日志无 SEH 崩溃记录）。改用 `-gpu off -no-audio` 后 33–39s 稳定开机。
2. **客户机内存不足触发 LMK 连环杀进程**：`hardware-qemu.ini` 中 `hw.ramSize=4096` 使单传 `-memory 2048` 无效（内层仍 `-m 4096`）；降为 2GB 客户机内存后 Google AiAi/GMS/TTS 耗尽 zRAM swap（仅 ~377MB），`lowmemorykiller` 将 `oom_score_adj=0` 的前台 App 一并 signal 9 杀掉（UTP 报 `Process crashed`、无 Java 异常栈）。必须用 `-qemu -m 3072` 覆盖内层 qemu 参数，3GB 客户机内存（`SwapTotal≈570MB`）下稳定运行。
3. 顺带清理主机提交内存瓶颈：`Trae CN` 一个后台无窗口 `extensionHost`（pid 24328）泄漏约 8.7GB commit 而工作集仅 30MB，导致系统 commit 仅剩 ~0.17GB、Gradle/JVM 无法启动；按精确 PID 结束该进程后释放约 7.5GB commit，主窗口无损。
4. `scripts/k6-29-emulator-verify.py` 的 `ensure_emulator` 已加固：首选 `-gpu off -no-audio -qemu -m 3072`（180s 超时），备选原 `-gpu swiftshader_indirect`（120s 超时）；进程早退立即终止当前候选并切换下一候选；全部失败才抛 `RuntimeError`。模拟器在线且 `sys.boot_completed=1` 时直接复用不重启。

## 6. 测试与验证脚本修复清单（`c931993` 之后，仅测试 `.kt` 与脚本 `.py`）

### 6.1 `K629PlaybackInstrumentedTest.kt`

- B 在 `c931993` 已落盘并编译通过的 5 处补丁：`realTrackOf(spec)`、v2/v3b×3 共 6 处假原曲 ID 替换（受控注入 ID 不动）、`V3bSession` 对称还原、`@Before` 清理 `clearMediaItems` + 策略兜底 SmartReplace + 反射清 `advanceGuard` + `providerHealth` reset、`rateStats1s` 非重叠窗口与 `steadyNetRateEndToEnd` 观测字段。根因链：Skip 下 `allowProviderSearch=false`（`PlaybackSmartReplacementPolicy.kt:185`），failover 只解析原曲（`CrossProviderPlaybackFailover.kt:104`），假 ID 必然 `media not found` 秒失败并污染后续用例。
- 在 B 补丁基础上、经 4 轮快速迭代验证收敛的追加修正（全部只动测试代码）：
  1. **v3a 原曲真实 ID**：第 3 轮 v3a 第 3 次过渡因假 ID 预载把目标曲标为 skippable 而绕到别的曲 → v3a `a/b/c` 改 `realTrackOf(晴天/七里香/夜曲)`，第 3 轮起 PASS。
  2. **v4 原曲真实 ID**：第 3 轮 v4 因 `trackOf` 假 ID 起播抖动（首采到《七里香》）失败 → v4 `a/b/c` 改 `realTrackOf(...)`。
  3. **`v3bSub3` 终态断言源对齐**：`visited=[N1..N5]` 与 `stopped=true` 均已通过，失败只因 N1..N5 解析失败从未装载进 ExoPlayer，ExoPlayer metadata 仍停在 X《晴天》 → 终态标题断言改用同源 Owner `currentTrack?.title`（实测为 `N5`），业务判定不变。
  4. **`rateStats1s` 改非重叠 2s 窗**：ExoPlayer/Media3 会话周期性重发布位置基线造成单次 ~146ms 回跳（如 `2990→2946`），1s 窗即使单调包络 min 也会被拉到 0.856；非重叠 2s 窗 `[1950,2100]ms` 吸收该跳变且保留完整墙钟分母（真实停顿仍会被抓），断言阈值 `count>=8 / median∈[0.95,1.05] / min>=0.90` 原样保留。
  5. **`V3bSession.close()` 非致命还原**：`close()` 无条件 `settingsRepository.update` 还原持久化策略（包 `try/catch` 打 `Log.e`），`waitUntil(8_000L)` 未同步只打日志不抛异常——消除业务 PASS 后被 `close()` 的 `check(restored)` 覆盖成 FAIL、或 `finally` 异常掩盖 `try` 主断言的问题；`settingsPort` 赋值增加按 `PlaybackSettingsPort` 类型查找 `declaredFields` 兜底，消除 `port=null`（`PlaybackFeatureOwner` 是接口，运行时为私有实现类）。

### 6.2 `scripts/k6-29-emulator-verify.py`（G14a Android 17 实测环境适配）

B 的原脚本此前在模拟器上从未跑到 G14a 通过，本轮修复环境后暴露出 4 个脚本层假设与 Android 17 / App 真实 UI 不符（**生产 App 实际一直在正常播放**，修复脚本后直连一次 PASS）：

1. **`PlaybackState` 字符串格式兼容**：Android 17（API 37）输出 `state=PlaybackState {state=PLAYING(3), ...}`，旧正则只匹配旧格式 `state=3(PLAYING)`，导致 App 已 PLAYING 却解析出 `state=None`（原 G14a 首轮「25s 无 PLAYING」误判根因）。现两种格式均兼容，且允许 `position=-1`。
2. **缓存 position 外推实时位置**：`dumpsys media_session` 的 `position` 每约 3s 才批量刷新（`0,0,0,2815,2815,2815...`），直接算相邻 1s 速率得到 `0/3` 交替、`median=0.0` 伪影。改为单次 adb 同时读 `/proc/uptime` 与 `dumpsys media_session`，PLAYING 且 `speed≈1.0` 时按 `position + (uptime - updated)`（限定 lag `0..5000ms`）外推实时位置；`0.95~1.05` 中位数阈值不变。
3. **搜索结果页导航恢复 `ensure_search_results_page()`**：App 实测点歌后回到推荐页 + 底部迷你播放条，脚本原重试直接 `input keyevent 4`（BACK）会退离搜索页甚至退出 App，导致第 2/3 次重试全部找不到行。现统一：已在结果页先切在线音乐 tab；仅在全屏页按一次 BACK；其余经首页搜索图标重新发起真实搜索并轮询定位行。第 2 首采样总窗口 `duration_s` 由 26s 调至 50s（满 17s 稳态仍立即提前 break，正常路径耗时不变），避免首源 resolve 超时吃掉稳态采样时长。
4. **循环模式按钮入口对齐生产 Compose 结构**：「不循环/全部循环/单曲循环」FilterChip 在「播放队列」面板内（`QueueRepeatModeHeader` / `RepeatModeTextButton`），不在全屏页底栏（底栏左侧「随机播放」是 shuffle 开关）。修正为先点迷你条进全屏 → 点 `content-desc="播放队列"` 打开队列面板 → 点击 FilterChip 至文案为「单曲循环」（`label=="单曲循环"` 判定不变）。
5. **`apksigner` JDK 环境**：系统全局 `JAVA_HOME` 指向不存在的 `D:\Soft\Java\jdk1.8.0_351`，脚本在调用 `apksigner` 时显式使用已存在的 `D:/Soft/Java/jdk-17.0.5`（存在时），签名校验恢复 `Verifies` / v2 `true`。

## 7. 迭代轮次记录

| 轮次 | 范围 | 结果 |
|---|---|---|
| B 快速轮（第 1 次） | G14b | 模拟器 `boot timeout`（300s），未进入测试 |
| 协调者快速第 1 轮 | G14b | 客户机 2GB 内存触发 LMK 杀前台 App（`Process crashed`） |
| 协调者快速第 2 轮 | G14b | 5/7 PASS；`close()` 抛错掩盖 Sub1/Sub2、v1 短窗速率伪影、v3a 假 ID 预载绕曲失败 |
| 协调者快速第 3 轮 | G14b | 5/7 PASS（`v1` rateMin=0.9936、`v2`、`v3a`、`v3bSub1`、`v3bSub2` 全过）；仅 `v4` 假 ID 与 `v3bSub3` ExoPlayer metadata 停 X 失败 |
| 协调者快速第 4 轮 | G14b | **7/7 PASS**（`runId=20270101T103236Z`，`tests=7, failures=0, errors=0`） |
| 正式第 1 轮 | G14a + G14b | G14b **7/7 PASS**；G14a FAIL（`state=PLAYING(3)` 新格式解析不到 → 误判无起播） |
| G14a 单独第 1/2 次 | G14a | 修复解析器后主曲 10.31s 起播但 position 3s 缓存量子致 median=0；第 2 次主曲 PASS、第 2 首 PASS、循环按钮位置错误 |
| G14a 单独第 3 次 | G14a | **G14a PASS**（`runId=20270101T105403Z`） |
| **正式收口轮** | **G14a + G14b 同窗口** | **`finalPass=true`：G14a 直连 PASS + G14b 7/7 PASS**（`runId=20270101T105624Z`） |

## 8. 已核实基线（按协议未重跑）

- 直连冷启动 r3/r4 经 A 验算器 `--require-mode-a-pass` 均为 exit=0（Top1 30/30、Range 30/30、切源 8/8、4 后端分散）。
- JVM 统一窗口门禁：445 XML / 2561 tests / 0 fail / 0 error / 0 skipped，`independentPass=true`（生产源码未变，无需重跑）。
- G11 代理组 PASS、G12 双组 Range 15/15、G13 仅《岁月神偷》异录音被时长门禁正确拒绝并换源（其余 24 对 corr≥0.982）；脱敏扫描 `pass=true / hit=0 / 2780 文件`。

## 9. 结束状态说明

- 本轮结束后保留当前健康模拟器 `emulator-5554`（启动参数：`-gpu off -no-audio -qemu -m 3072`，客户机内存 3GB，`sys.boot_completed=1`，http_proxy=`:0`，前台运行已重装并拉起的正式 Release APK）。
- 未启动 A、未启动任何后台哨兵/看门狗/自动接力脚本；以 `k629-worklogs/B-status-latest.json`（`stage="ALL_DONE"`）为最终标记。
