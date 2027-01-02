# K6.31 G-FIX 验证报告（轮 2 收口 / 诚实判定：G14 未全过）

- 分支：`work/android-community-discovery`
- 远端 `master` 保护值：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未合并、未 push、未 force）
- 提交链：`7fd4183`（G-FIX 代码）→ `c5a4dbc`（纯证据归档）→ `da7368a`（修复轮 1）→ `ea46360` → `be944b6`（修复轮 2 最终）
- 最终判定：**`GATE_FAILED` + `G14_BLOCKED_FINAL`**（`G14_RAW_PASS=false`），未进入 W2 长测与 W3 UX-Q1

## 1. 门禁与出包结果

| 轮次 | Commit | 零缓存门禁 | 签名 Release APK | 说明 |
|---|---|---|---|---|
| 轮 0 | `7fd4183` | **PASS**：449 XML / 2605 tests / 0 fail / 0 err / 0 skip / cache=0 | `versionName=7fd4183` / `versionCode=174` / SHA256 `1bbfa087e9dc21712c7ab75b1427615f1fb3c185d0bb92ce7da63dadd1dba6ef` | 证书 `e31e2f1c…f9a` 与历史一致 |
| 轮 1 | `da7368a` | **PASS**：450 XML / 2608 tests / 0 fail / 0 err / 0 skip / cache=0 | `versionName=da7368a` / `versionCode=176` / SHA256 `ab51a0a12514bcea4d250d6cf67a9a7ffa794f66d185fac8c60f7f79d0d04208` | 2608 = 2605 + 3 新用例；证书一致 |
| 轮 2 | `be944b6` | **两次尝试均 FAIL**（详见下） | **未构建**（门禁不过严禁出包） | 轮次 2/2 硬上限到 |

轮 2 门禁第 1 次：`seg1=0`、`seg2=1`，`:provider:runtime:desktopTest` 的 `K629AggregateUrlPolicyDetailTest`（"DNS超时" 80ms 超时与 200ms delay 竞态）失败：`DNS超时 必须 fail-closed 拒绝连接 expected null, but was:<https://m801.music.126.net/a.mp3>`。
轮 2 门禁第 2 次：`seg1=0`、`seg2=1`，`:provider:stellarwave:desktopTest` 的 `K625StellarWaveIdentityAndFallbackTest`（"网易Top1为RyaVocal翻唱且4平台顺序不同时首选仍为周杰伦原唱"）失败：`java.util.NoSuchElementException: Collection contains no element matching the predicate`。

两处失败均位于 seq=16 §2.1 白名单之外的 provider 模块，与本轮唯一生产文件 `PreloadWindowController.kt` 无调用关系；轮 2 定向单测（`:androidApp:testDebugUnitTest --tests "*Preload*"` 21/0/0/0 + `:feature:playback:desktopTest` K631/队列/自然推进 45/0/0/0）全绿。按任务书「门禁两次尝试仍失败 → 分支 C」，不再改码、不出包、不叠 UX 提交。门禁失败证据见 `docs/evidence/k6-31/gate-r2-failed-be944b6/`。

## 2. G14 逐项结果

### 2.1 G14a（Release 直连）

- 轮 0（3 轮）：主曲持续播放 PASS（速率中位 0.9978）；`secondTrack` 失败；`repeatUi` PASS。
- 轮 1 首跑 `20270102T145918Z`：G14a 输入抖动（`UIAutomationError` 未找到首页搜索入口，非网络阻断），主曲/secondTrack/repeatUi 均未执行。
- 轮 1 干净重测 `20270102T151055Z`：主曲 PASS（起播 8533.6ms / 速率中位 1.002）、`repeatUi` PASS、`secondTrack` FAIL。

`secondTrack` 失败性质：**`UPSTREAM_NO_TRUE_SOURCE`**，非门禁穿透。探针实证（`docs/evidence/k6-31/g14-gfix-run042152Z/g14a-probe2-logcat.log.sanitized`）：点击 `晴天(加速挑战版)` 对应的 `stellarwave-aggregate:kw:199556587` 行两次 `resolve failed trackId=stellarwave-aggregate:kw:...` → `播放候选全部失败：EXCEPTION` → `没有可播放的来源`；G-FIX-1 身份门禁按设计拦截错配 payload，守卫随后推进到队列中另一条自身元数据自洽的 `晴天 / RyaVocal` 翻唱行（trackId 与点击行不同），脚本朴素标题断言将其判为 `titleSwitched=false`。严禁修改 G14 脚本判据或放宽门禁去硬凑。

### 2.2 G14b（instrumented 7 用例）

| 轮次 / runId | v1 | v2 | v3a 三段 gapAudibleMs | v3bSub1/2/3 | v4 | 结论 |
|---|---|---|---|---|---|---|
| 轮 0 `20270102T041419Z` | — | — | 未执行（Gradle daemon JVM OOM 环境崩溃） | — | — | 环境抖动 |
| 轮 0 `20270102T042152Z` | PASS | PASS | 最大 2788ms | Sub3 偶发停滞 | PASS | 6/7 |
| 轮 0 `20270102T044450Z` | PASS | PASS | 最大 3007ms | 全 PASS | PASS | 6/7 |
| 轮 1 `20270102T145918Z` | PASS | PASS | `499 / 2861 / 729` | 全 PASS | PASS | 6/7 |
| 轮 1 `20270102T151055Z` | PASS | PASS | `760 / 2673 / 536` | 全 PASS | PASS | 6/7（中位 760ms 达标，最大超 2500ms 线 173ms） |
| 轮 2 | — | — | 未跑（门禁失败，无签名包） | — | — | 不可验证 |

v3a 结构性根因与修复轨迹：
1. 轮 0 根因：QUEUE 绕回首项仅在末位才进入预载窗口，且 `NATURAL_ADVANCE_RESOLVE_TIMEOUT_MS=5s`，冷解析来不及。
2. 轮 1（`da7368a`）：`PlaybackFeatureOwner.lookaheadWindowEntries()` 接入 `earlyWrapEntryForWindow()`，在倒数第 2 首即把环绕首项入窗（先红后绿：红测「以七里香为 current 的 lookahead=[[夜曲]] 缺晴天」）。v3a 最大间隙 3007 → 2673ms，仍未过 2500ms 线。
3. 轮 2（`be944b6`）：`PreloadWindowController.ensurePumpLocked()` 由「pumpJob 存活即 return」改为按空闲 worker 槽即时补位，滚动窗口追加的环绕项不再排在慢冷解析之后；3 条硬不变量单测（并发峰值 ≤2、旧 token 隔离、`takeInFlight` 复用）全绿。但该轮全量门禁两次被白名单外 provider 测试打断，**设备端未验证**，不得宣称已修复 v3a。

协调方提示的备选根因（`PlaybackPreloadRegistry.onReady` 的 generation 守卫静默丢弃已就绪预载、`FuoPlaybackService.kt:397` `ACTION_UPDATE_LOOKAHEAD` 的 generation 守卫）因 `FuoPlaybackService.kt` 为全文件零改动红线，本次未改动也未在设备端排除；需在后续由协调方决定是否放宽该红线或由上游处理。

## 3. 基线与状态

- 2A 基线 `longtail-40.jsonl` / `longtail-summary.json`、stage3 基线 `longtail-40-stage3.jsonl` / `longtail-stage3-summary.json`、`apk-info-k631.json`、`*-backup.json` 均未改动。
- `docs/evidence/k6-29/` tracked 文件已恢复 HEAD（`git diff` 为 0），`screenshots/run-*` 与 `hs_err*` 未提交，logcat 均提交脱敏版（`<redacted>`）。
- 轮 0/轮 1 证据归档：`g14-gfix-run041419Z-envcrash/`、`g14-gfix-run042152Z/`、`g14-gfix-run044450Z/`、`g14-gfix-r1-20270102T145918Z-inputjitter/`、`g14-gfix-r1-20270102T151055Z/`；门禁/APK 备份 `*-r0-7fd4183-backup.json`、`*-r1-da7368a-backup.json`。
- 本回合未进入 W2（40 首 gfix 长测）与 W3（UX-Q1），`G14_RAW_PASS=false`。

## 4. 待协调方决策

1. 是否在更安静的构建环境重跑轮 2 全量门禁（两次失败均为 provider 模块时序/上游波动），以验证 `be944b6` 的预载泵调度修复；
2. 或回滚轮 2 提交（`ea46360` / `be944b6`，用普通 revert commit，禁 force），以轮 1 `da7368a` 作为 G-FIX 基准；
3. `secondTrack` 上游缺 `晴天(加速挑战版)` 真源需上游/产品策略决策，客户端不得改门禁或脚本断言。
