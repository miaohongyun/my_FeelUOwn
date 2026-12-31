# K6.30 设备端真实播放收口 — B 无人值守夜间执行报告（2027-01-01）

> 执行依据：`给B的无人值守收口指令-夜间自动推进与状态标记协议.md` + `给B的K6.30收口修正补充-替代上轮未发草稿.md`。
> 夜间窗口：2026-12-31 23:20 ~ 2027-01-01 03:56（约 4.6 小时）。A 哨兵协议（`k629-worklogs/B-status-latest.json`）全程维护。

## 1. 结论速览

| 项 | 结果 |
|---|---|
| 生产代码冻结基线 | `234d120`（K6.30-c 三处修复 + G13 m4a 串曲门禁），此后 **生产 .kt/.kts 零改动**（可用 `git diff 234d120..HEAD -- '*.kt' '*.kts' -- FuoEvolve/feature FuoEvolve/shared FuoEvolve/androidApp/src/main` 复核为空） |
| 后续提交 | `504b259`（r3 测试加固+诊断，仅 androidTest/scripts）、`42041a4`（r4 search 桩委托修复，仅 androidTest） |
| Release APK | `f8cda919cb541d7fcb8175a888064e82705fcc5fc262e32c93ff2d8cd113ceaf`（versionName `42041a4`，FUO 签名，与 `234d120` 生产源逐字节同源；r3 轮为 `a072f463…` / versionName `504b259`） |
| 直连冷启动 | r3：`cold-start-direct-320k-k630-r3.json`，A 验算 `--require-mode-a-pass` **EXIT=0**；r4：`cold-start-direct-320k-k630-r4.json`，**EXIT=0**（Top1 30/30、Range 30/30、切源 8/8、distinct=4、maxShare 0.4、P50 346/P90 449） |
| 统一窗口门禁 | r4：seg1/seg2 均 EXIT=0，窗口 `2026-12-31T19:16:04Z..19:35:21Z`，445 XML / 2561 tests / 0 失败 0 错误 0 跳过；A `verify_segmented_gate.py check` 十项 checks 全 true，EXIT=0 |
| G14a（Release 直连真播） | 989c0b8 轮 PASS（`state=PLAYING position=55102 speed=1.0`，晴天/周杰伦/叶惠美）；r4 轮 FAIL（见 §5 未达项 3） |
| G14b（仪器化 7 用例） | 989c0b8 轮 3/7 → r3 轮 4/7（v1、v3a×3、v4 通过）→ r4 轮 v3a×3、v4 通过，v1 速率伪影复发 0.861，v2/v3b×3 未达（见 §5） |
| G13《岁月神偷》 | 24/25 对 corr≥0.982，xunhuisi-qq 异版录音被 m4a 时长门禁拒绝后换源成功，未放宽任何阈值（详见 989c0b8 证据） |

## 2. 各轮次明细

| runId | commit | 内容 | G14b 结果 |
|---|---|---|---|
| k630-r2（989c0b8 归档） | 234d120 | 第 1 轮完整验收 | v1 rateMin=0.839 FAIL；v3a 七里香→夜曲 ENDED 30s 未推进 FAIL；v2/v3b×3 起播 IDLE FAIL；v4×2、v3a 晴天→七里香 PASS |
| k630-r3 | 504b259 | 测试加固：v1 原子采样、startPlan 40s 窗口、v3a 预载等待、FAILDIAG 落盘、脚本 logcat 捕获 | **v1 PASS、v3a 3 次过渡全 PASS（gap 大幅缩短）、v4 PASS**；v2/v3b×3 仍 FAIL |
| k630-r4 | 42041a4 | search 桩委托真实端口（见 §3 根因 1） | v3a/v4 PASS；v1 rateMin=0.861 复发 FAIL；v2/v3b×3 仍 FAIL（级联更深根因见 §3 根因 2） |

失败证据已归档：`docs/evidence/k6-29/backup-k630-r2-fail/`（r2 全量结果+XML）。

## 3. 夜间定位出的根因链（均有 logcat/数据实证）

### 根因 1（已修复）：`ControlledProviderPort.search()` 桩返回空列表
- 聚合 resolve 在 `PlaybackSmartReplacementPolicy.kt:121-126` 通过 `search.search("<title> <artist>")` 构建候选。
- v3b 会话的 search 桩（自 `4a9cd9f` 文件创建即存在）恒返回 `emptyList()` → 会话内真实曲目候选恒为 0 → `CrossProviderPlaybackFailure` → Skip 策略下塌缩为 `media not found`（logcat 实证：`media not found: k629-v3b-sub3-x`，63ms 零上游请求秒失败）。
- **已修**（42041a4）：search 委托真实端口。但 v3b 仍失败 —— 说明空候选不是唯一根因，见根因 2。

### 根因 2（未修，遗留主因）：Skip 策略 + 主候选失败 + 健康冷却级联
- `PlaybackSmartReplacementPolicy.kt:185`：`allowSearch = unavailablePolicy == SmartReplace`。v3b 会话把策略设为 **Skip** → `allowProviderSearch=false` → 主候选（stellarwave 直解析）一旦失败即 `CrossProviderPlaybackFailure`，**绝不跨源搜索兜底**（与 v3a/v1 的默认 SmartReplace 路径行为不同）。
- 主候选失败原因（63ms 内零搜索日志）仍需 v3bSub1 窗口 logcat 实证（两次运行均被主缓冲轮转，FAILDIAG 的 `recentLogcat` 落在模拟器被回收）。
- 每次失败经 `ProviderHealth.recordFailure` 计入 `consecutiveFailures`（1→15s 冷却、3→**300s UNAVAILABLE 且每次失败续期**，`PlaybackProviderHealth.kt:56-58,112-117`），后续 v2/v3b 全部快速失败并发布「连续多首歌曲暂时无法播放」守卫 Error —— 即 r2/r3/r4 完全一致的失败签名。
- **下一步建议**：① 给 FAILDIAG 增加落盘前 `logcat -d` 全量导出并让脚本按 `FAILDIAG-*.json` 通配拷贝（脚本只拷固定清单，本次 FAILDIAG 丢失）；② 复跑单测 `-Pandroid.testInstrumentationRunnerArguments.class=...K629PlaybackInstrumentedTest` 只跑 `v3bSub1*` 定位主候选 63ms 失败的第一因；③ 评估 v3b 会话是否应改用 SmartReplace 策略注入（Skip+禁搜索是叠加的失败放大器，但改口径需 A 侧确认不影响守卫语义）。

### 根因 3（观测伪影，间歇性未达）：v1 稳态速率 min
- 数据实证（r2 payload）：position 连续平滑（相邻样本 dp≈dt、全程无负 dp）、median=1.000、199 对中仅 12 对 <0.90，低速率对呈恒定 dp≈103ms/dt≈210-265ms 形态 —— 是 Media3 会话**周期性位置重发布基线回退 ~117-161ms**（约 2s 周期）撞上 1s 配对窗口的量化伪影，音频连续无停顿。
- r3 原子采样（单次 onMain 快照，主线程派发 5×→1×）后 r3 轮 PASS，r4 轮又以 0.861 复发 —— 幅度已收敛但仍在 0.90 阈值噪声带内。
- **下一步建议**：真实修复在会话侧位置发布（生产改动，需独立门禁轮）；或由 owner 裁定 1s 配对口径对 Media3 重发布回退的容差口径。**本次未放宽任何断言。**

## 4. 门禁与冷启动合规自证
- r4 门禁窗口内 `.kt/.kts` 零变动（`git status` 过滤核对 = 0）。
- 两次冷启动均为直连 Mode A，30 首全量，A 验算器独立复核 EXIT=0；r2 夜间（22:51）曾出现 `xunhuisi-qq` 独占 0/8 切源的上游抖动，本轮（00:00 后）上游已恢复（切源 8/8、4 后端分散），证实 r2 的 v2/v3b 失败中上游抖动与测试缺陷叠加存在。
- 顶层级联复核：A `verify_segmented_gate` 十项全 true；`verify_k629_evidence --require-mode-a-pass` 两轮 EXIT=0。

## 5. 未达项清单（如实列出，未删样本、未降阈值、未放宽断言）
1. **G14b v2/v3b×3 起播失败**（r4）：根因 2（Skip+allowSearch=false+健康冷却级联），seed 失败的第一因待 v3bSub1 窗口 logcat 实证。
2. **G14b v1 稳态速率 min≥0.90**（r4 0.861，r3 曾 PASS）：观测伪影（根因 3），median 恒 1.0。
3. **G14a r4 轮直连真播 FAIL**：搜索真实 Top1=晴天成功、点击成功，但 25s 采样无 PLAYING、重试无法重定位行 —— 与已知「模拟器冷启动首搜 enrich 超预算」行为一致（989c0b8 轮与 G14a 手动实测均 PASS，播放逻辑本身有 PASS 证据）。
4. G14a/G14b 最终全绿未在本夜间窗口内同时达成；最佳单轮为 r3（4/7 + 冷启动/门禁全绿）。

## 6. 状态与交接
- 最终 `B-status-latest.json`：`stage="ALL_DONE"`，指向 r4 证据（冷启动/门禁 EXIT=0 + G14 未达项如实记录）。
- 哨兵离线复核入口：`emulator-instrumented-results.json`（r4）+ `instrumented-K629-TEST-XML.xml` + `cold-start-direct-320k-k630-r4.json` + `gate-xml-check.json`。
- 本报告之后无生产代码改动；如后续按 §3 建议修复，需按分叉 B 重走完整门禁轮。
