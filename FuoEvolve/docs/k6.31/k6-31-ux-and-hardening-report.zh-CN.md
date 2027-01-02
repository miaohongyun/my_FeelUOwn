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
| 最终 HEAD | `73ae213`（代码）/ `7c5e79a`（证据追加，不含代码改动） |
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

<!-- G14_RERUN_SECTION -->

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

<!-- A3_SECTION -->

## 7. UX 截图

<!-- UX_SCREENSHOT_SECTION -->

## 8. 脱敏扫描与提交清单

<!-- SANDBOX_SECTION -->
