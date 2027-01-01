# K6.31 阶段 2 扩展验证报告（阶段 2A 模拟器实测完成，2B 真机待插线执行）

> 日期：2027-01-01
> 依据计划书：《K6.31-三阶段执行计划书-2扩展验证-3UX优化-1合并出包.md》（用户拍板路线 2 → 3 → 1）
> 诚实口径声明：本报告严格区分 `PASS` / `FAIL` / `TRANSFER_TO_2B` / `SKIPPED`。凡未达计划书 Gate 的指标一律如实标注未达标，不通过改口径粉饰；所有生产问题只定位与记录根因，留待阶段 3 统一修复。

---

## 0. 基线与自证（生产零改动）

| 项目 | 实测值 |
| --- | --- |
| 验证起点 commit（也是本报告提交前 HEAD） | `70a01392cb2484f2864c2fe629eb494f5a405bc9`（K6.30 收官点） |
| 工作分支 / master | `work/android-community-discovery` / `master = fc05530c09966dedacb413168a1dc6fda0d3afe1`（未动） |
| 被测 Release APK SHA256 | `f8cda919cb541d7fcb8175a888064e82705fcc5fc262e32c93ff2d8cd113ceaf`（覆盖安装到模拟器，与 K6.30 收官包逐字节一致） |
| 模拟器与启动参数 | `emulator-5554`（AVD `Medium_Phone`），`ensure_emulator` 首选参数 `-gpu off -no-audio -qemu -m 3072`（3GB 客户机内存防 LMK） |
| 网络链路 | 模拟器 `settings get global http_proxy = :0` 大陆直连（弱网注入场景临时改 `10.0.2.2:17897`，每次测完均在 `finally` 还原 `:0` 并回读确认） |
| 生产源码改动 | **0**（`git status -- '*.kt' '*.kts'` 为空，相对 `70a0139` 生产 `.kt/.kts` 无 diff） |
| 阶段 2 前置工具修复（工作区非仓库文件） | `B-side-tools/verify_real_device.py` 新增 `STATE_NAMED_RE` 兼容 Android 17 `state=PLAYING(3)`，`NONE(0)` 保持 `None`；新增 4 条单测共 **43/43 全绿**；原文件备份为 `verify_real_device.py.bak-20270101-k631` |

---

## 1. 2A-1 长尾 40 首 Top1 原唱与起播矩阵

脚本：`scripts/k6-31-longtail-verify.py`（复用 `k6-29-emulator-verify.py` 的 `state=PLAYING(3)` 解析、`uptime - updated` 实时位置外推、ADBKeyboard 中文输入；每首 JSONL 追加落盘，首点与重试独立字段互不污染）。
原始数据：`docs/evidence/k6-31/longtail-40.jsonl`、汇总 `longtail-summary.json`。

### 1.1 总体结果与 Gate-2A1 对照

| 指标 | 实测结果 | 计划书 Gate-2A1 | 判定 |
| --- | --- | --- | --- |
| 首点 Top1（「在线音乐」视觉首行）原唱率 | **36 / 40 = 90.0%** | ≥ 90% | 踩线 PASS |
| L1 经典港台层 Top1 原唱率 | **10 / 10 = 100%** | ≥ 95% | PASS |
| L2 内地流行 / 别名层 Top1 原唱率 | 9 / 10 = 90%（买辣椒也用券别名正确命中；光年之外漏过 live\|伴奏） | — | — |
| L3 独立/民谣/古风/说唱层 Top1 原唱率 | **10 / 10 = 100%** | — | — |
| L4 长尾/同名干扰层 Top1 原唱率 | 7 / 10 = 70%（喜欢你指定邓紫棋给了黄宁 Cover；牡丹亭外/米店首轮未拿到有效卡片） | — | — |
| **首点 30s 内起播率** | **29 / 40 = 72.5%** | **≥ 90%** | **FAIL（未达标）** |
| 重搜后重试起播成功（独立口径） | 4 / 9（首点失败且有结果的 9 首中 4 首重试成功，重试起播延迟仅 **1.21s / 1.47s / 3.26s / 4.18s**） | — | 说明首点候选/解析路径存在异常 |
| 起播版本偷换（点原唱播成 Live/Cover） | **4 例**：#10 遇见、#14 光年之外、#32 喜欢你、#33 阴天（另复核时《米店》亦在播 `米店(Live)`） | 0 例 | **FAIL（严重体验问题）** |
| 已起播 29 首稳态速率（2s 非重叠窗 median） | 全部在 `[0.9945, 1.0009]`，`startedWithBadRateIndices = []` | 全部 ∈ [0.95,1.05] | PASS |
| 首点起播延迟分布 | P50 = **8.22s**；min = 2.16s；max = 20.29s（>10s 起播共 7 首） | — | 偏慢（冷长尾源解析链长） |
| FATAL EXCEPTION / E 级 AndroidRuntime | **0** | 0 | PASS |

### 1.2 11 首首点未起播清单与日志分类

| 序号 | 查询词 | 重试是否起播 | 首点窗口内 `resolve failed` 命中的后端前缀 | 日志归因 |
| --- | --- | --- | --- | --- |
| #1 | 晴天 周杰伦（`am force-stop` 后冷启动首搜） | 否 | `tx` | 全为腾讯 tx 源单次 ~8s「音频资源加载超时」 |
| #12 | 成都 赵雷 | 是 | `wy`, `tx` | 网易云 wy → 腾讯 tx 依次 ~8s 超时 |
| #20 | 云烟成雨 房东的猫 | 否 | `wy`, `kw`, `tx` | 网易/酷我/腾讯三源轮番 ~8s 超时 |
| #21 | 南山南 马頔 | 是 | `kg`, `wy`, `tx` | 轮换候选日志中出现 `南山南 (DJ辉少版)`（队列/候选混入 DJ 版证据）；`LosslessEnhancer` 仅打印传入 title，本身返回 null 未换歌 |
| #28 | 华阴老腔一声喊 谭维维 | 是 | `tx`, `kw` | tx、kw 各 ~8s 超时 |
| #34 | 山丘 李宗盛 | 是 | `wy` | 连续两个不同 wy trackId 各 ~8s 超时 |
| #36 | 牡丹亭外 陈升 | —（首轮无卡片） | 无（未点击） | 复核截图显示搜索框被 IME 首字损坏为 `:丹亭外 陈升`，且前排为群星/翻唱/Cover（陈升原版在大陆源版权缺失，详见 §2） |
| #37 | 米店 张玮玮 | —（首轮无卡片） | 无（未点击） | 复核截图显示 App 回到推荐首页、迷你播放条正在播 `米店(Live)`（同队列偷换链路，详见 §2.1） |
| #38 | 历历万乡 陈粒 | 否 | `tx`, `wy`, `kw` | 多源 ~8s 超时后触发 `advance guard stopped after 5 consecutive failed advances`（守卫按设计防死循环生效） |
| #39 | 下一站茶山刘 房东的猫 | 否 | `wy` | 同一 wy 源连续多个候选 ~8s 超时后触发 advance guard 停止 |
| #40 | 漠河舞厅 柳爽 | 否 | `wy`, `tx` | wy、tx 单次 ~8s 超时叠加 |

> 单次失败间隔稳定在 **~8.0–8.1s**：30s 首点窗口最多串行消化 3–4 个候选超时就被判失败，或者进入队列推进切到别的条目。而重搜后 4 首重试均在 1.2–4.2s 起播，强烈提示**首点与重搜时的候选集/后端健康冷却状态存在差异**，而非这 4 首歌物理上无源。

---

## 2. 根因定位（只读源码核实 + 实测证据，供阶段 3 直接执行）

### 2.1 【P0-A】点一首原唱却把整页搜索结果（含 Live/翻唱/DJ）装进队列，原曲超时后被队列内变体「偷换」

- **核心代码位置**：`shared/src/commonMain/kotlin/org/feeluown/mobile/app/AppFeaturePortAdapters.kt:47-65`
  ```kotlin
  override fun playResult(index: Int) {
      val state = searchController.uiState.value
      val tracks = state.searchResults   // ← 整页结果，未按版本纯度过滤
      ...
      playbackQueue.playTracks(tracks = tracks, index = index, ...)
      closeSearch()                      // ← 关搜索页回推荐页，失败推进后用户在迷你条看到另一版本
  }
  ```
- **为什么 `isBindable` / `isReplacementCompatible` 都没拦住**：
  - `TrackIdentityAnchor.isBindable`（`core/model/.../TrackIdentityAnchor.kt:155`）版本校验非常严格（`anchorRelevant != candidateRelevant` 即 false），`CrossProviderPlaybackFailover.isStrictSearchCandidate`（`feature/playback/.../CrossProviderPlaybackFailover.kt:337-352`）与 `PlaybackSmartReplacementPolicy.isReplacementCompatible`（同目录 `PlaybackSmartReplacementPolicy.kt:461-482`）也都做了 `SongVersionMatcher.conflicts` 硬拦截——它们管的是「跨源替换候选」。
  - **但队列自然推进（自动切下一首 `nextSkipping` / 失败推进）播的是队列内下一首 `MusicTrack`，属于「播放队列内条目」，不经过上述跨源候选门禁！**
- **实测证据链（同一根因的 4 个独立表现）**：
  1. #10 点列表 Top1 `遇见 / 孙燕姿（白羽毛之恋录音室专辑）` → 13.2s 起播的却是 `遇见 (Live)`（`resolveSwapped=true`）；
  2. #33 点列表 Top1 `阴天 / 莫文蔚（作品李宗盛）` → 起播变成 `阴天(Live)`（`resolveSwapped=true`）；
  3. #21 南山南失败窗口 logcat 出现正在解析的 track 为 `南山南 (DJ辉少版)`；
  4. #37 复核截图 `docs/evidence/k6-31/recheck-midian.png`：画面回到推荐首页，底部迷你播放条正在播放 **`米店(Live)` / 河乐队…张玮玮…**。
- **阶段 3 最小修复方案（推荐 B 方案，不破坏音乐 App「点列表可继续听列表」习惯，同时守住版本底线）**：
  - 保留 `playResult` 的上下文队列，但在**非用户主动触发的失败自动推进 / 无源自动跳过（`nextSkipping` 或 advance guard 自动推进路径）**中：以用户最初点击的锚点曲目版本集合为基准，自动跳过与锚点版本冲突的队列项（如用户点的是录音室原唱，自动推进时绝不自动切到 Live/伴奏/Cover/DJ 项；用户**手动点「下一首」**则不受此限制）。
  - 或叠加方案 A：点选非 Live 曲目时过滤掉队列中标题/版本明确冲突的项后再入队（需评估对「搜索后连续听歌」预期影响，倾向 B 方案更精准）。
  - 门禁红线：不得放宽 `isBindable`、不得改 `SongVersionMatcher.conflicts` 双向相等语义（`SongVersionMatch.kt:66` 单向冲突定义已很清晰）。

### 2.2 【P1-B】`mergeLogicalSearchTracks` 只在「同组内」挑代表，跨组结果未按原唱纯度重排，导致 Live|伴奏 / Cover / 群星版居 Top1

- **代码位置**：
  - `shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/SearchFeatureBindings.kt:247-289`：`mergeLogicalSearchTracks` 用 `LinkedHashMap` 按首次插入顺序分组，最后 `return groups.values.map { it.representative }` —— **跨组顺序完全等于上游 `roundRobin(results)` 或聚合 provider 原始插入顺序**。
  - 同文件 `searchTrackPriority`（约 293-312 行）计算的 `identityBonus`（录音室 +15 / Live 等 -40 / COVER -60）**只在同一 `recordingKey` 组内二选一当代表时比较**，而 `LibraryTrackIdentity.resolve`（`core/model/.../LibraryTrackIdentity.kt:131`）把 `versionKinds` 拼进了 `versionKey`（`material = "$normalizedTitle|$artistKey|$versionKey"`），导致 Live、Cover、伴奏与原唱**根本不在同一个组里，永远不会在组内 PK**！
  - `AppSearchResultOperations.tracks(results)`（`SearchFeatureBindings.kt:317-327`）直接返回 `mergeLogicalSearchTracks(...)`，没有做跨组稳定排序。
- **实测证据**：
  - #14 `光年之外 邓紫棋` Top1 = `光年之外 (live|伴奏)` / `邓紫棋 & 艾热`（`SongVersionMatcher` 本可识别 `live` 与 `伴奏`，但因跨组不重排而排到最前）；
  - #32 `喜欢你 邓紫棋` Top1 = `喜欢你 (Cover G.E.M. 邓紫棋)` / **黄宁**（Cover 括号里带原唱名 `G.E.M. 邓紫棋`，上游相关性/歌手匹配加分使其在原唱之前返回，`mergeLogicalSearchTracks` 未压后）；
  - 复核截图 `docs/evidence/k6-31/recheck-mudan.png`：Top1 = `牡丹亭外 / 群星`，下方依次为苏思蓉选秀版、索宏磊 Cover（陈升原版大陆无版权，群星/翻唱也未被压到后面）。
- **阶段 3 最小修复方案**：在 `AppSearchResultOperations.tracks`（或 `mergeLogicalSearchTracks` 末尾）对 `groups.values.map { it.representative }` 按 `searchTrackPriority(track)` 做**稳定降序排序**（同分保持原插入顺序，Kotlin `sortedByDescending` 本身稳定）。配套补 JVM 单测：`Cover` 标题括号含原唱歌手名、`(live|伴奏)` 小写拼接、群星版三类条目不得排在录音室原唱前；跑门禁确认 Top1 冷启动率只升不降。
- 附加小坑：`searchTrackPriority` 中 `(track.durationMs ?: 0L) < 45_000L` 会把 `durationMs = null`（未知时长）当成 0ms 短试听扣 20 分，建议改为 `durationMs != null && durationMs < 45_000L`。

### 2.3 【P0-C】首点 30s 起播率仅 72.5%，而重搜后 1.2–4.2s 即可起播

- 现象见 §1.2：首点失败后重搜（第二次导航点击）有 4/9 在 1.2–4.2s 成功；冷启动首搜《晴天》甚至首点与重试 4 次 `tx:` 源全部 8s 超时。
- 待阶段 3 排查方向（不在阶段 2 盲改生产）：
  1. 首次点击时的 `StellarWaveProvider` 内部候选池排序与重搜后的差异（健康度快照 `providerHealth` 是否把首点失败的源冷却了、重搜是否因此换到了健康后端）；
  2. 音频流 `HttpDataSource` 单次 read timeout 固定 ~8s 是否过长（首曲竞速/首字节预算），在 SmartReplace 下是否把串行 failover 轮次预算耗尽，或在触发 `advance guard` 5 次连续失败后把后续健康候选也一并阻断；
  3. 预载（preload）对未播候选的健康标记是否误把可播源标为 skippable（K6.30 测试中已出现过假 ID 预载污染健康度的先例）。
- 红线：不放宽 `isBindable`、不把默认策略从 SmartReplace 强改（也不得为了测试把默认 SmartReplace 改 Skip）、不降 G14b 阈值。

### 2.4 【P2-D】「在线音乐」内层子标签停留在「综合」，ADBKeyboard 偶发首字丢失

- 截图 `recheck-mudan.png` 显示外层选「在线音乐」（音源 tab）后，内层分类子 tab 默认停在「综合」，旁边还有「歌曲 43」子标签。后续脚本与人工验收若要严格对齐纯歌曲列表，应在 `tap_online_songs_tab()` 后再点内层「歌曲」chip（当前 `list_song_cards` 通过 `更多操作` desc 过滤已只取歌曲行，未造成假原唱，但可见列表受内层分类影响）。
- ADBKeyboard 在 `ADB_CLEAR_TEXT`（仅 sleep 0.3s）后立刻发 `ADB_INPUT_B64`，偶发与 IME 组合态冲突导致首字变成冒号（实测出现 `:丹亭外 陈升`）。脚本侧可将间隔提到 0.6s 并在触发搜索前强制再回读一次 EditText 确认 `token in readback`；用户手动点屏幕输入不受 ADBKeyboard 影响。

---

## 3. 2A-2 弱网 / 断网恢复结果

原始数据：`docs/evidence/k6-31/robustness-results.json`（首轮未对齐采样的 W1/W2 快照保留在 `W1_initial_snapshot_only` / `W2_initial_snapshot_only` 字段备查，补测后结果在 `W1`/`W2`）。

| 场景 | 实测结果 | 判定 |
| --- | --- | --- |
| **W1 首曲慢连接**（全域名首包 +4s 延迟，代理真实命中 `music.163.com`、`u.y.qq.com`、`search.kuwo.cn`、`songsearch.kugou.com` 等 API 域名） | 补测《七里香》**9.35s 起播**（搜索 API 也叠加了 +4s 延迟），1s 节拍对齐 18s 采样 9 个 2s 窗速率 **median = 1.0，min = 0.9933** | **PASS** |
| **W2 播放中音频流断流** | 两轮注入（建连快照 64KB 断流、热开关 `closeAllTunnels` 关闭全部活跃代理隧道）均未切断非 B 站音频流（`closedActiveTunnelEvents=0`）：原因是**非 B 站音频流连接不经过系统 `http_proxy`**，代理只覆盖搜索/解析 API 层；期间歌曲始终正常播放（`http_proxy` 已还原 `:0`） | **TRANSFER_TO_2B_AUDIO_DIRECT**（不判 PASS 也不判生产 FAIL，转真机弱 Wi-Fi/路由器限速验收） |
| **W3 飞行模式断网恢复** | 播放《平凡之路》中开飞行模式 20s 后关闭，恢复网络后 **1.41s** 恢复连续播放（20s 断网期间 media_session state 未掉出 3，靠缓冲/会话维持，`sawBlockedState=false` 已如实记录） | **PASS**（预算 ≤10s） |

## 4. 2A-3 后台 / 前后台切换 / 来电模拟结果

| 场景 | 实测结果 | 判定 |
| --- | --- | --- |
| **B1 息屏后台连续播放 5 分钟** | Home + 灭屏（`keyevent 26`）5 分钟，每 30s 一次共 11 次采样**全部 `state=3`**，曲目始终为《成都 / 赵雷》，position 从 `7706ms` 单调平滑推进到 `309292ms`（净推进 301.6s），0 崩溃 | **PASS** |
| **B2 20 轮 Home / 回 App 高频切换** | 20 轮循环每轮检查 state、曲名与 `dumpsys media_session` 中 PLAYING 会话块数：`anomalyCount=0`（无暂停异常、无双重出声叠音、无串曲），0 崩溃 | **PASS** |
| **B3 模拟来电 20s**（控制台 `gsm call` / `gsm cancel`） | 来电 20s 内 20 次采样 `state` **全部为 2（PAUSED，音频焦点正确让位）**；挂断后最后 4 次采样全部恢复 `state=3` 自动播放 | **PASS_OBSERVED**（模拟器控制台 gsm 已真实触发音频焦点暂停与挂断恢复；真机通话场景仍在 2B 复核一次） |

> 环境复原确认：robustness 脚本 `finally` 与补测脚本均强制还原 `http_proxy=:0`（回读确认 `:0`）、`airplane_mode_on=0`（回读确认 `0`）、代理子进程已 `terminate`、规则文件已置 `enabled=false`、屏幕已唤醒解锁。

---

## 5. Gate-2A 结论与带入阶段 3 的《生产修复候选清单》

**Gate-2A 总体结论：部分通过，未全绿（符合计划书「允许已归因未达标项进入阶段 3 修复，严禁 FAIL 写 PASS」条款）**。
- 达标项：L1/L3 层 Top1 原唱 100%、总 Top1 90% 踩线；已起播速率 100% 正常且 0 崩溃；W1/W3、B1/B2/B3 全部 PASS。
- 未达标项：首点 30s 起播率 72.5%（目标 ≥90%）；队列偷换版本 4+ 例（目标 0）；Top1 跨组未降权致 Live|伴奏/Cover 居首 2 例。

带入**阶段 3 批次 3.1（最高优先级生产根因，建议排在纯 UX 改动之前或同批独立 commit）** 的清单：

| 优先级 | 编号 | 根因摘要与代码位置 | 最小修复与验收方式 |
| --- | --- | --- | --- |
| P0 | FIX-K631-1（偷换版本） | `AppFeaturePortAdapters.kt:47-65` `playResult` 整页入队 + 队列自动推进不走 `isBindable`/`isReplacementCompatible`，导致原唱失败自动切到队列内 Live/Cover/DJ | 在自动失败推进路径跳过与用户原始锚点版本冲突的队列项（手动点「下一首」仍按队列顺序）。先写 JVM 单测复现「原唱超时推进不得切 Live」再改实现；修后重跑本 40 首矩阵要求 `resolveSwapped=0` |
| P1 | FIX-K631-2（Top1 跨组不重排） | `SearchFeatureBindings.kt:247-327` `mergeLogicalSearchTracks` / `AppSearchResultOperations.tracks` 只组内挑代表，跨组按插入顺序输出；`durationMs=null` 误扣试听分 | `tracks()` 输出前按 `searchTrackPriority` 稳定降序排序；`durationMs` 判空改为显式非空比较。补 Cover 括号带歌手名、`live\|伴奏`、群星版单测；重跑 40 首验证 Top1 原唱率从 90% 提升 |
| P0 | FIX-K631-3（首点起播慢/超 30s） | 首点串行命中 tx/wy/kw/kg 单次 ~8s 音频加载超时（30s 仅 3–4 次），重搜后 1.2–4.2s 起播 | 对比首点与重搜候选池差异、健康度冷却与预载污染、音频首字节超时预算与 failover 并发竞速；严禁放宽 `isBindable`。修后重跑 40 首目标首点 30s 起播率 ≥90% |
| 工具 | FIX-K631-4（脚本输入/子标签） | `ADB_CLEAR_TEXT` 后 0.3s 过短偶发首字变冒号；外层「在线音乐」内层默认「综合」 | `k6-31-longtail-verify.py` 输入前 sleep 0.6s、触发搜索前强制二次回读；`tap_online_songs_tab` 后尝试点内层「歌曲」chip |

---

## 6. 2B 真机验收待执行清单（需要用户插一次 Android 手机）

> 前置已完成：`B-side-tools/verify_real_device.py` 已修复 Android 17 兼容（43/43 单测通过）；若合并/修复阶段 3 后要测新版生产包，2B 也可放在阶段 3 的新 Release 包上做一次复测。
> 用户操作：手机开「USB 调试」数据线连电脑（弹窗点允许），关闭手机 Wi-Fi 代理/VPN；在仓库根或 `B-side-tools` 目录按以下步骤执行。

| 步骤 | 命令（工作目录 `C:\Users\alum\WorkBuddy\spaces\2026_12_24_15-34-13\B-side-tools`） | 通过标准 |
| --- | --- | --- |
| R0 核对包一致 | `python -B verify_real_device.py check-apk --local-apk E:\mypro\.wb_d_ws\FuoEvolve\androidApp\build\outputs\apk\release\androidApp-release.apk` | `verdict=MATCH` |
| R1 跨风格 3 首起播（原唱与速率） | `python -B verify_real_device.py measure-play --duration 25 --expect-title 晴天 --expect-artist 周杰伦 --out r1-qingtian.json`（再换 南山南/马頔、富士山下/陈奕迅 各一次） | 三次退出码均 `0`（Top1 原唱、rateMedian∈[0.95,1.05]），且**播出来的不是 Live/Cover** |
| R2 手动切歌间隙 | `python -B verify_real_device.py measure-transition --out r2-transition.json --max-duration 120 --max-gap-ms 2500` | 退出码 `0`（`gapAudibleMs ≤ 2500ms`） |
| R3 断网恢复 | `python -B verify_real_device.py measure-recovery --out r3-recovery.json --max-recover-ms 10000` | `recoveryFromBlockedMs ≤ 10000` |
| R4 真机来电/微信语音 + 后台 10 分钟 + 弱 Wi-Fi（补齐模拟器覆盖不到的 W2 音频流弱网） | 同步运行 `python -B verify_real_device.py logcat-check --duration 120 --out r4-logcat.json` | 通话时不外放、挂断后行为正常；锁屏切 App 10 分钟不断播；弱 Wi-Fi 下能切源/跳过无源不卡死；`hasFatal=false` |
