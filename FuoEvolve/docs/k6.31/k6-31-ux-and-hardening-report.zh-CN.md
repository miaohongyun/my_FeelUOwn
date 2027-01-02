# K6.31 阶段 3 收口验证与出包报告（UX 加固 + F-1~F-4 收口 + 门禁/出包/G14/长尾）

> 日期：2027-01-02
> 依据任务书：《K6.31-AgentA执行任务书-阶段3收口验证与2B出包准备.md》 + 《K6.31-给A补充任务书-出包前英文版本词边界与小项收口.md》（F-1~F-4，F-5 未做）
> 诚实口径声明：本报告严格区分 `PASS` / `FAIL` / `BLOCKED`。G14 未全过如实标注未收口，不通过改口径或放宽断言粉饰；失败根因逐条给出证据路径。

---

## 0. 基线与提交链

| 项目 | 实测值 |
| --- | --- |
| 起点 commit | `01da73b`（阶段 3 前基线） |
| 本阶段修复提交 | `918a558`（A0 复审修正：显式版本搜索意图加权 + 自动推进护栏口径对称）、`73ae213`（补充批次 F-1~F-4）、`7c5e79a`（证据归档） |
| 最终 HEAD | 被测代码 HEAD `73ae213`（G14/A3 实测包即此代码产物）；证据/报告提交链 `7c5e79a` → `a5b2606` → `c06d001` → 本自查补充提交（SHA 以 `A-progress.log` 的 `REPORT_PUSHED`/`A4_DONE` 心跳为准） |
| 工作分支 | `work/android-community-discovery`，远端与本地一致（`git ls-remote` 核对） |
| master | `fc05530c09966dedacb413168a1dc6fda0d3afe1`（保护值，全程未合并、未 push） |
| 上一阶段报告 | `docs/k6.31/k6-31-extended-validation-report.zh-CN.md`（阶段 2A/2B，本报告是其阶段 3 延续） |

## 1. A0 复审六点结论（commit 918a558）

1. **P1-B 显式版本搜索误伤：确认存在，已修复**。`mergeLogicalSearchTracks` 接收 `query`，`SongVersionMatcher.kindsOf(query)` 非空时对 `LibraryTrackIdentityResolver.versionKinds.containsAll(requestedKinds)` 的候选 +100 加权；`SearchResultOperations` 新增默认方法 `tracksForQuery/mergeForQuery`，`SearchController.search()` 6 处调用点透传 `keyword`。新增 3 个测试（`ChineseSearchMergeTest.explicitLiveQueryRanksLiveVersionFirst` 等）。
2. **P0-A 护栏对称性：已修复**。`isAutoAdvanceVersionCompatible` 两侧统一 `candidateVersionKinds` 口径（标题/专辑为主、无标记兜底平台标签），`normalizeTitle` 不同或为空放行；QUEUE 绕回只加过滤未改索引语义；`handleNaturalTrackEnded→nextSkipping` 与手动 `transport.next()` 未改。
3. **P0-C 无损等待预算：代码链复核安全**（`original!=null&&enhanced==null→return original`；`original==null→throw originalFailure`；`waitMs<=0` 在 `isCompleted` 之后不误挂起；`sessions` finally 清理无泄漏）。残余 8s 边界以 A3 长尾数据验证（见第 5 节）。
4. **UX 兼容**：`SearchRoute(` 全仓唯一调用点 `AppNavHost.kt:205`；`pendingTrackId` 仅同曲拦截；`userFacingPlaybackErrorMessage` 保留纯中文原文（iosTest `"资源解析失败"` 兼容）。
5. **静态合规**：`git diff 01da73b..HEAD -- '*.kt'` 扫描无新增明文直链/token/cookie；无 `console.log`/`println` 遗留。
6. **push**：`918a558`+`c377b87` 已推远端。

## 2. 补充批次 F-1~F-4（commit 73ae213）

| 项 | 内容 | 状态 |
| --- | --- | --- |
| F-1 | 英文版本词尾界意图识别：`explicitQueryVersionKinds` 引入尾界判定，`Live Forever`/`Cover Me`/单词 `Solo` 不再误判为版本词；`遇见 Live`、`遇见 (Live)`、`遇见 Live 版`、`晴天 DJ`、`晴天 伴奏` 均正确识别 | DONE（协调方复核合格） |
| F-2 | 平台标签护栏测试补充（`K631AutoAdvanceVersionGuardTest`） | DONE |
| F-3 | 长尾脚本卡片稳定签名（`top_sig` 加入 joined 文本，防同名卡抖动误判） | DONE |
| F-4 | 错误脱敏扩展（`TECHNICAL_ERROR_LEAK_PATTERN` 增加 `AndroidRuntime`/`FATAL EXCEPTION` 等模式），测试同步 | DONE |
| F-5 | 无损增强预算 P2 参数微调 | **未做**：预算保护（F-5 涉及 `LosslessPlaybackBinding` 参数联动，改动会牵连本轮已收口的 P0-C 契约与 8s 上限验证窗口；按补充任务书“可选”与夜间纪律保稳跳过） |

**F-1 已知边界（P2 留档，不阻塞）**：裸拉丁尾词 `Long Live`/`Under Cover` 仍会触发版本词识别；`晴天Remix`（无空格连写）、`晴天-Live`（连字符）、`遇见 Live (2024)`（尾缀括号年份）漏识别。已按补充任务书要求写档，不在本轮改码。

## 3. A1 零缓存门禁（最终 HEAD `73ae213`）

| 指标 | 实测值 | 判定 |
| --- | --- | --- |
| 门禁窗口 | `2027-01-01T15:56:51Z` → `16:05:15Z`（`build/k6-29-gate-start/end.txt` UTC） | OK |
| 分段 | seg1 `ciArchitectureCheck ciAndroidTest`、seg2 `ciDesktopTest :desktopApp:test`，均 exitCode=0 | OK |
| XML | 448 个（≥基线），全部 timestamp 在窗口内；唯一测试类 447，基线 443 全覆盖（missing=[]） | OK |
| 测试总数 | 2587 tests / 0 failures / 0 errors / 0 skipped（≥2583） | OK |
| 缓存 | 日志 Test 任务行 `cacheOrUpToDateLineCount=0`（零 FROM-CACHE/UP-TO-DATE），`--rerun-tasks --no-build-cache` | OK |
| extraTestClasses | K631AutoAdvanceVersionGuardTest、K631MiniPlayerAndErrorPresentationTest、LosslessPlaybackBudgetTest、K630XunhuisiM4aDurationGuardTest（均为本阶段新增，合理） | OK |
| 校验脚本 | `python -B scripts/k6-29-gate-xml-check.py` exit 0，`pass:true` | OK |
| 说明 | seg2 命令追加 `-Porg.gradle.java.installations.paths=...` 仅声明本机 JDK25 toolchain 路径（desktopRuntime/desktopApp 要求 Java 25），未放宽任何测试/构建任务；命令原文在 `gate-segments-k631.json` segments[1].command | — |
| 证据 | `docs/evidence/k6-31/gate-summary-k631.json`、`gate-xml-check-k631.json`、`gate-segments-k631.json`、`k6-29-gate-k631.log`；`docs/evidence/k6-29/gate-xml-check.json` 已恢复 HEAD 基线版本（工作区校验产物不覆盖历史 K6.30 证据） | — |

## 4. 最终签名 Release 包（`73ae213`）

| 项目 | 实测值 |
| --- | --- |
| APK 绝对路径 | `E:/mypro/.wb_d_ws/FuoEvolve/androidApp/build/outputs/apk/release/androidApp-release.apk` |
| SHA256 | `4c1961db9fad92e9f5325557bc1d3703922892076b3e3217218365a5c39e4638` |
| versionName / versionCode | `73ae213` / `169`（origin/master merge-base 计数不可用时回退 HEAD 提交计数，规则记录于 `apk-info-k631.json`） |
| 签名证书 | DN `CN=FuoEvolve K6.18 Test, OU=Local Test, O=FuoEvolve, L=Local, ST=Local, C=CN`；证书 SHA-256 `e31e2f1c3412bba422b02aa3a89defac60904a68e141ee60d2579e13d26b1f9a`（与 K6.18 起历史测试 keystore 完全一致，apksigner verify exit 0，v2 scheme） |
| 构建命令 | `source build/k6-27-logs/signing.env`（`FUO_SIGNING_*` 四要素）+ `JAVA_HOME=D:/Soft/Java/jdk-17.0.5 ./gradlew.bat :androidApp:assembleRelease` |
| 2B 真机安装命令 | `adb install -r -g E:/mypro/.wb_d_ws/FuoEvolve/androidApp/build/outputs/apk/release/androidApp-release.apk`（安装前可 `sha256sum` 核对上表 SHA256） |

## 5. G14a/G14b 模拟器验收（第 1 轮 runId `20270101T162201Z` + 复测）

### 5.2 干净重测第 1 轮（runId `20270102T015438Z`）——与失败现场完全同签名

按 seq=9 纪律执行完整脚本干净重测 1 轮（模拟器由 `ensure_emulator` 拉起、Release 包 `install -r -g`、`http_proxy=:0`、versionName=73ae213/versionCode=169 核对通过）：

| 项 | 结果 |
| --- | --- |
| G14a 主曲 | PASS（起播 9337.8ms，速率中位 1.0015，单曲循环 UI PASS） |
| G14a secondTrack | **FAIL，与 162201Z 同签名**：上游第 2 行仍为 `晴天(加速挑战版)`，实播 `晴天/RyaVocal` |
| G14b | 其余 6 项 PASS；`v3a` 夜曲→晴天 **FAIL 同签名**（12s 空窗落 `七里香`，三次预载未命中） |
| 结论 | 三连复现（162201Z / 00:30 单测 / 015438Z）确定性成立，不再第 2 轮盲目重试；按纪律 `G14_BLOCKED`，阶段 3 G14 未全过收口 |

### 5.3 G14a 双层根因（按 seq=10 第 0.5 节补充客户端放大机制）

**第一层（诱因，上游）**：本轮 logcat 实锤——第二次 `USER_SELECTION` 的 `play source trackId=11:11:stellarwave-aggregate:tx:0039MnYb0qxYhV` 与第 1 首晴天（`10:10:...:tx:0039MnYb0qxYhV`）**后端媒体 ID 与流 URL 完全相同**（`C600003Qui1q2u1Zho.m4a`）：上游聚合搜索把「晴天(加速挑战版)」行映射到了原唱录音；该条目 payload 元数据为 `晴天/RyaVocal`（搜索行标题 ≠ resolve 元数据）。结果 JSON 中 `replacement_strategy` 无记录 → 非 SmartReplace 路径。

**第二层（放大，客户端 `73ae213` 已核实的代码事实）**：`FuoPlaybackService.resolvePlayback`（`FuoPlaybackService.kt:680-683`）在 resolve 返回后无条件 `track.copy(title = payload.title…, artists = payload.artists…, album = payload.album…)` 回写队列条目元数据（`artists/album` 连 `parts.isEmpty()` 保护都没有）；且 `origin==ORIGINAL` 直命中路径**不走 `isReplacementCompatible` 版本/歌手一致性复核**（`PlaybackSmartReplacementPolicy` 仅对替换候选校验）。因此上游错配的 payload 元数据被原样采纳并展示。

**因果链结论**：上游条目数据不一致（诱因）+ 客户端 ORIGINAL 直命中路径缺解析后身份复核并无条件回写元数据（放大）。按纪律本轮不改码（改断言被禁止；换 APK 会失去 A3 窗口），两条最小修复建议留给用户拍板：
1. ORIGINAL 命中后增加 `SongVersionMatcher.conflicts`/歌手一致性复核再采纳 payload 元数据（**不放宽护栏，而是补齐 ORIGINAL 分支校验**）；
2. QUEUE 队尾时把绕回首项纳入预载窗口（不改 5s/8s 预算、不改 Skip/护栏语义）——修复 G14b v3a。

### 5.4 佐证材料

- 失败现场 1：`docs/evidence/k6-31/g14-fail-73ae213-run162201Z/`（13 个证据 JSON + 2 轮截图）
- 失败现场 2：`docs/evidence/k6-31/g14-fail-73ae213-run20270102T015438Z/`
- 根因分析：`docs/evidence/k6-31/g14-fail-root-cause-analysis.json`
- `docs/evidence/k6-29/` 全部 tracked 基线文件均已恢复 HEAD 版本（两次归档后各恢复一次，工作区干净）

### 5.0 失败现场归档与根因（第 1 轮）

失败现场（13 个 k6-29 证据文件 + 2 轮截图）已归档 `docs/evidence/k6-31/g14-fail-73ae213-run162201Z/`，`docs/evidence/k6-29/` 目录已恢复 HEAD 基线不混入失败数据；根因全量证据见 `docs/evidence/k6-31/g14-fail-root-cause-analysis.json`。

- **G14a `secondTrack` FAIL（runId 20270101T162201Z）——上游条目数据不一致，非代码缺陷**：
  - 脚本 `k6-29-emulator-verify.py:628-647` 固定取锚点行后第 2 行（`rows[anchor_idx+1]`），该行内容完全取决于上游实时搜索结果排序；
  - K6.30 通过现场期望 `晴天 (Live)`（元数据一致，pass）；本轮上游第 2 行变为 `晴天(加速挑战版)`，点击后 1s 内即实播 `晴天 / RyaVocal`（state=3、位置正常增长）——即时出元数据排除智能替换链路（替换需先搜候选），证明 payload 直接来自该条目 resolve；
  - 「加速挑战版」「RyaVocal」在全仓 fixture 中不存在（仅出现于失败证据与历史 real-network 证据）→ 均为真实上游数据；上游搜索行标题与 resolve 元数据不一致属上游数据质量问题；
  - 点播路径不走自动推进，42d8e58 失败推进护栏不参与。按纪律：上游条目异常不改码、不改断言。
- **G14b `v3a` 夜曲→晴天 FAIL——QUEUE 绕回目标不在预载窗口 + 冷解析超 5s 预算**：
  - `maybePublishLookaheadWindow/dispatchLookaheadWindow` 的 `afterCurrent = displayQueueEntries().drop(1)` 在当前曲为队尾时为空 → 绕回目标（mainQueue[0]）永不预载（该逻辑 913a98d 引入，K6.30 已存在同一盲区）；
  - `NATURAL_ADVANCE_RESOLVE_TIMEOUT_MS=5000` K6.30 已存在（git -S 确认），非 K6.31 新增收紧；
  - K6.30 通过时绕回解析偶然 <1s 完成；本轮夜曲 t≈3.8s ENDED 后 12s 空窗（≈5s 解析超时 + ≈7s 候选解析）落 `七里香`，`nextPreloadReadyBeforeSeek=false`，失败时 `preloadReady=1 preloadFailed=0` → 绕回目标从未进入预载，非护栏误杀；
  - 候选修复方向（后续放行后实施）：RepeatMode.QUEUE 队尾时把绕回首项纳入预载窗口（不改 5s/8s 预算、不改 Skip/护栏语义）。本轮不改码，原因见第 5.1 节决策。

### 5.1 不改码决策依据

G14a 属上游数据问题，任何不触碰断言的代码改动都无法使其转绿；而按补充任务书衔接规则，更换新 APK 后若 G14 仍 FAIL 则**不得跑 A3**，将失去 40 首长尾数据窗口。故本轮 APK 保持 `73ae213` 产物（SHA256 `4c1961db…`），按 seq=9 纪律干净重测后如实标注未收口。

## 6. A3 长尾 40 首后测（`longtail-40-stage3.jsonl`，不覆盖 2A 基线）

### 6.1 实测包身份（A3 启动前核对）

| 项 | 实测值 |
| --- | --- |
| 安装包 | 签名 Release（先 `adb uninstall` 再 `install -r -g`，非 G14 残留 Debug 包） |
| versionName / versionCode | `73ae213` / `169`（dumpsys 实测回读） |
| APK SHA256 | `4c1961db9fad92e9f5325557bc1d3703922892076b3e3217218365a5c39e4638` |
| 代理 | `settings get global http_proxy = :0` |
| G14 JSON 佐证 | `releaseReinstalledAfterTests=true`（脚本 finally 重装行为已核对；B8 建议的 `DEBUGGABLE` 断言/buildFlavor 标注作为脚本改进项留档，本轮未改脚本） |

### 6.2 总体结果 vs 2A 基线

数据文件：`docs/evidence/k6-31/longtail-40-stage3.jsonl`（40 行全量）+ `longtail-stage3-summary.json`；**2A 基线 `longtail-40.jsonl`/`longtail-summary.json` 未覆盖**。

| 指标 | 2A 基线 | 阶段 3 实测 | 目标 | 判定 |
| --- | --- | --- | --- | --- |
| 首点起播率 firstClickStartRate | 29/40 = 72.5% | **37/40 = 92.5%** | ≥90% | **达标 ✅**（+20pp） |
| Top1 原唱率 top1OriginalRate | 36/40 = 90% | **37/40 = 92.5%** | 基线不允许倒退（任务书理想 ≥95%） | **提升 2.5pp，未倒退**；未达理想 95% 如实标注 |
| 版本偷换 resolveSwappedIndices | [10,14,32,33]（4 个） | **[33]（1 个）** | 目标 0 | **4→1 显著收敛**，未达 0 如实标注 |
| 单曲全过 singleFullPassCount | 25（基线文件值；协调方独立复核口径 26） | **32** | 任务书理想 ≥34 | 未达理想值，如实标注 |
| 起播延迟 P50 | 8217.5ms | **7339.8ms** | 任务书理想 <6000ms | 改善 877ms，未达理想值 |
| 起播延迟 Max | 20291.9ms | **17192.8ms** | — | 改善 |
| `inputRetypeCount` | — | **0**（40 首合计，F-3 稳定签名生效后输入层零重输） | — | ✅ |
| 致命异常 fatalExceptionTotal | — | **0** | — | ✅ |

**诚实结论**：核心口径「首点起播 ≥90%」「对基线不倒退」达标；任务书的理想值（Top1 ≥95%、全过 ≥34、P50 <6s、swaps=0）未全数达成，差口全部来自上游数据/排序/版权（见 6.3 归因），非客户端代码偷换（唯一 swap 命中 #33 为上游串烧条目冒名）。

### 6.3 未达标样本逐首归因（7/40）

| index | query | 现象 | 归因 |
| --- | --- | --- | --- |
| #27 | 牵丝戏 银临 | 起播 9.6s，2s 窗速率中位 0.9287（min 0.8602，**样本窗数仅 2**） | 曲目正确（牵丝戏/银临，top1 原唱）；`rate2s` 短窗口（count=2）下起播初期位置外推易受缓冲抖动影响——属上游源窗口特征与门禁口径 [0.95,1.05] 的交叉，非偷换；按纪律不改阈值，如实保留 |
| #29 | 经济舱 Kafe.Hu | 实播 `经济舱/KEY.L刘聪` | 上游同名不同歌手排序：KEY.L刘聪版排前，Kafe.Hu 版未命中 → 上游排序问题 |
| #32 | 喜欢你 邓紫棋 | 实播 `喜欢你/徐佳莹` | 上游排序/版权：邓紫棋版未排 Top1 → 上游问题 |
| #33 | 阴天 莫文蔚 | 实播 medley `他不爱我+阴天+爱+…`（14.2s 起播） | `resolveSwapped` 命中：上游把串烧条目标成《阴天》（top1 行文本为 阴天/莫文蔚·作品李宗盛）→ 上游条目数据不一致 |
| #36 | 牡丹亭外 陈升 | 实播 `牡丹亭外/群星` | 上游原唱版权缺失，命中翻唱聚合 → 上游问题 |
| #38 | 历历万乡 陈粒 | Top1 卡片正确（原唱）但 30s 不起播、重试失败 | 上游该条目 resolve/流不可用（2A 基线同失败样本） |
| #40 | 漠河舞厅 柳爽 | Top1 卡片正确（原唱）但 30s 不起播、重试失败 | 同上（2A 基线同失败样本） |

**对照 2A 基线改善的样本（节选）**：#01 晴天、#10 遇见（基线 swap）、#12 成都、#14 光年之外、#20 云烟成雨、#21 南山南、#28 华阴老腔一声喊、#32→仅剩排序问题、#37 米店（基线无卡片，本轮 4175.5ms 起播且 Top1 原唱）。

### 6.4 F-1/F-3 对 A3 无影响的独立复核（引用 B6）

B 侧（`B-side-review/B6-73ae213增量只读审计.md`，工作区文件不入主仓库）等价脚本扫描 `SONGS` 40 个查询词：`explicitQueryVersionKinds` **全部返回 empty**（A3 全部走原唱纯度重排路径，不受 `Long Live` 等英文尾词 P2 边界影响）；F-3 `input_search_query` 每次输入前执行 `ADB_CLEAR_TEXT`、BACK 后重进新输入框，无新旧 query 拼接风险。本轮 `inputRetypeCount=0` 实测与之一致。

## 7. UX 截图

### 7.1 实拍截图（`docs/evidence/k6-31/ux-screenshots/`，全部来自本机模拟器实拍 73ae213 Release 包，无任何后期加工）

| 文件 | 场景 | 说明 |
| --- | --- | --- |
| `ux-10-pending-cold-start.png` | **MiniPlayer Loading 分档** | 冷启动后点播《晴天(抒情钢琴版)》，mini player 显示 `正在匹配最佳音源…` + 圆形加载指示（`miniPlayerSpecialStatusText` 分档文案实拍） |
| `ux-03-fullplayer-playing.png` | **FullPlayer 正常播放态** | 《晴天》全屏播放器：封面/在线音乐·SQ 标签/进度条/控制栏 |
| `ux-01-pending-row-and-mini-loading.png` | MiniPlayer 正常播放态 | 搜索点播《晴天》后 mini 播放态（上一轮实拍，佐证状态流转） |
| `ux-02-search-preview-tags.png` | 搜索结果页 | 「周杰伦 晴天」实时结果（含 `晴天(加速挑战版)`/`晴天(抒情钢琴版)`/`晴天/RyaVocal` 行，与 G14a 上游漂移同源，佐证 5.3 节） |
| `ux-05-mini-error-state.png` / `ux-09-error-or-playing.png` | 长尾失败样本复测 | 《历历万乡》《漠河舞厅》（2A 基线失败样本）本轮均起播 → 佐证 6.3 节「上游间歇性可用」归因 |

### 7.2 未能采集的场景（如实说明，不伪造）

- **搜索行内 pending 徽标**：点播后 App 即切换出搜索列表焦点，行内 `正在连接音源…` 徽标存在时间 <1s 且被 mini player 遮挡，`uiautomator` dump 证实 loading 文案出现在 mini player（ux-10 已覆盖同一状态）；行内特写未采集到。
- **`试听片段` 标签**：本轮上游实时返回的搜索结果中未出现 preview-only 行（3 次向下滚动 + dump 关键字扫描均无「试听」文本），无法自然触发。
- **FullPlayer Error 柔和提示条**：原计划用长尾失败样本（#38 历历万乡/#40 漠河舞厅）触发，但复测时上游可用性恢复、两曲均正常起播（这本身构成 6.3 节「上游间歇性可用」的佐证），错误态无法自然产生；未拿旧包截图冒充。

## 8. 脱敏扫描与提交清单

### 8.1 脱敏扫描

对本次新增/修改的文本证据（`docs/k6.31/k6-31-ux-and-hardening-report.zh-CN.md`、`docs/evidence/k6-31/` 下本轮 JSON/JSONL/README/gate 归档）执行 `token=|sign=|vkey=|Cookie|isure|stream\..*\.(qq|net)\.` 明文扫描：命中 **0**（归档 `gate-xml-check.json` 中出现的 `qqmusic/build/test-results/...` 为模块路径名，非流直链/凭据）；PNG 截图 12 张单独计数（二进制，不参与文本扫描）。logcat 中出现的真实流 URL 仅存在于本地 `build/` 工作产物，未入库。

### 8.2 提交清单

| commit | 内容 |
| --- | --- |
| `918a558` | A0 复审修正（显式版本搜索意图加权 + 护栏口径对称），4 文件 +80/-12 |
| `73ae213` | 补充批次 F-1~F-4（英文尾界/护栏测试/长尾稳定签名/脱敏扩展）+ 测试 |
| `7c5e79a` | 73ae213 失败 G14 现场归档（run162201Z）+ A1 门禁/APK 证据，k6-29 基线恢复 |
| `a5b2606` | G14 复测同签名失败证据（run20270102T015438Z）+ 根因分析 + 报告骨架 |
| 本报告 commit | 本报告完稿 + A3 stage3 长尾数据（longtail-40-stage3.jsonl / longtail-stage3-summary.json）+ UX 截图 |

（本报告与 A3 数据、UX 截图同笔提交，SHA 见 `A-progress.log` 的 `REPORT_PUSHED` 心跳）

### 8.3 脚本改进建议（本轮未实施，按纪律保持脚本基线与 73ae213 一致）

1. `k6-29-emulator-verify.py`：G14a 前对安装包加 `DEBUGGABLE` 断言（`aapt dump badging | grep "application-debuggable"`），结果 JSON 增加 `buildFlavor` 字段，杜绝 Debug 包污染 G14a 判定。
2. `k6-31-longtail-verify.py`：`--out` 默认值改为必显式传参，从根上杜绝误写 2A 基线路径的可能。
3. `FuoPlaybackService.resolvePlayback`（G14a 修复建议，见 5.3）：ORIGINAL 直命中路径补 `SongVersionMatcher.conflicts`/歌手一致性复核后再回写 track 元数据（不放宽护栏，补齐校验）。
4. `PlaybackFeatureOwner` 预载窗口（G14b 修复建议，见 5.0）：RepeatMode.QUEUE 队尾时把绕回首项纳入 lookahead 窗口（不改 5s/8s 预算、不改 Skip/护栏语义）。

### 8.4 遗留与风险

- **G14 未全过收口**（G14a secondTrack 上游数据不一致 + 客户端放大；G14b v3a 绕回未预载）——两条最小修复建议待用户拍板后再走完整链（改码 → 门禁 → 新包 → G14）。
- 任务书理想指标未全数达成（Top1 92.5%<95%、全过 32<34、P50 7.34s>6s、swaps 1≠0），差口全部归因上游（见 6.3），无代码偷换证据。
- F-1 英文尾词 P2 边界（`Long Live`/`晴天Remix`/`晴天-Live`/`遇见 Live (2024)`）与 F-4 脱敏漏 `key=`/`apikey=`/`sk-`（`sign=` 子串误伤 `design=`）留档待后续批次。
- B 侧复核文件（`B-side-review/B6-73ae213增量只读审计.md`）按 seq=10 要求未提交进主仓库。
