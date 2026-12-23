# K6.21 最终验收报告

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；基线 `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）；master `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动。
- 唯一评价标准：**普通中国大陆家庭用户安装后能否直接搜索中文歌曲并稳定听到完整、合法授权的歌曲**；不是代码看起来完成。
- 相关报告：`k6-21-overview` 及 A–H 各阶段报告；证据 `docs/evidence/k6-21/`（含 `manifest.json`）。

## 1. 工程验收：GO

| 验收项（任务 I 13.1） | 结果 | 依据 |
|---|---|---|
| 架构边界无回归（无万能 Repository/Controller、无新 Gradle 模块、依赖方向正确） | PASS | 38 模块与 K6.20 一致；新增仅 `:feature:cast` 内 2 个源码 + 2 个测试文件，`checkCastFeatureBoundaries` 通过 |
| 搜索与回退稳定、设置无回归 | PASS | 沿用 K6.20 聚合底座与迁移机制；`ciArchitectureCheck`、`ciAndroidTest`；用户关闭不被迁移重新启用 |
| 歌词匹配正确（解析/渲染/人工关联保护/不伪造） | PASS（PARTIAL 覆盖） | `k6-21-lyrics-quality`；身份匹配无多维评分已如实记为缺口，未伪造逐字歌词 |
| 下载及离线正常（逐曲许可门控 fail-closed） | PASS（真机 NOT_RUN） | `k6-21-personal-library-e2e`；代码与 Mock 测试覆盖，真机端到端未运行 |
| 投屏模块通过测试 | PASS（真机 NOT_RUN） | `:feature:cast:desktopTest --rerun` 66 项通过（含既有 49 项回归），DLNA 失败分类缺陷已如实记录 |
| 电视歌词原型满足安全要求 | PASS（安全架构原型） | `TvLyricsSession`/`TvLyricsSnapshot` 17 项新增单测通过；不启动网络监听、不暴露音源地址/凭据、不代理任意 URL |
| 所有新增测试实际执行 | PASS | 见第 2 节回归数据（非全 UP-TO-DATE） |
| Android、Desktop、iOS 编译正常 | PASS | 见第 2 节回归数据 |
| 安全策略不放宽 | PASS | `k6-21-security-review`；最终脱敏扫描 0 真实客户端敏感命中 |

## 2. 自动化回归与构建

| 项目 | 结果 | 证据 |
|---|---|---|
| 全量回归命令 | `allTests :androidApp:testDebugUnitTest ciArchitectureCheck ciAndroidTest :androidApp:assembleDebug` → `BUILD SUCCESSFUL in 8m 55s`（EXIT=0；928 actionable tasks: 95 executed, 833 up-to-date） | `docs/evidence/k6-21/automated-regression.log` |
| JUnit XML 计数 | **624 套件 / 3754 用例 / 0 失败 / 0 错误 / 0 跳过**（较 K6.20 620/3720 净增 4 套件 / 34 用例 = `TvLyricsSessionTest` 13 + `TvLyricsSnapshotTest` 4 共 17 项新增测试在 desktopTest 与 testAndroidHostTest 各执行一次） | `build/test-results/**` |
| 新增测试实际执行 | `:feature:cast:desktopTest --rerun` 实际执行 `BUILD SUCCESSFUL`（66 项通过：新增 17 + 既有 49） | `docs/evidence/k6-21/cast-desktop-test-rerun.log`、`tv-lyrics-prototype-tests.json` |
| 架构与 CI 检查 | `ciArchitectureCheck`、`ciAndroidTest`、`checkCastFeatureBoundaries` 通过 | `automated-regression.log` |
| Android Lint | `BUILD SUCCESSFUL`，0 errors / 42 warnings（与 K6.18–K6.20 持平） | `lint-ios-release.log` |
| iOS 编译 | `IosSimulatorArm64` 全量目标通过（含新增 `:feature:cast` 电视歌词原型源码） | `lint-ios-release.log` |
| Release APK | 仓库外测试 keystore 签名 `BUILD SUCCESSFUL in 4m 29s`，10,489,762 bytes，SHA-256 `509b8072…`，apksigner v2 Verifies（非正式发布签名） | `release-signed-build.log`、`build-report.txt` |

工程验收 **PASS**。自动化与 Mock 网络通过不代表真机听音、合法授权或电视兼容通过。

## 3. 曲库验收：PARTIAL（合法授权维度 NO-GO）

| 独立统计项（13.2） | 实测 | 判定 |
|---|---|---|
| 200 首严格身份命中率 | 179/200（89.5%，沿用 K6.20 技术口径） | 达成 |
| 完整音频技术可播放比例 | 176/200（88.0%，STREAM_VERIFIED 且非试听） | 达成（技术口径） |
| 授权已核实的可播放数量（现代中文商业） | **0** | **未达成** |
| 默认配置可播放的现代中文商业歌曲数量 | **0** | **未达成** |
| 现代中文商业歌曲合法覆盖 | **0**（52/54 为技术口径，不代表已核实第三方集成授权） | **未达成** |
| 开放授权中文音乐数量 | Commons / Internet Archive / 12134 等许可清晰，但现代中文流行≈0、大陆直连不可达，综合非 A | 部分 |
| 独立完整线路数量 | 170/200（85.0%）≥2 条独立线路 | 达成（技术口径） |
| 稳定无损来源数量 | **0**（批量 0；vkeys q10 单样本不可复现） | **未达成** |
| A 类合规上游 | **0**（35 候选逐项审计，未凑数） | **未达成** |

**曲库判定 PARTIAL**：技术覆盖与多线路回退延续 K6.20 且未改分母、未删失败样本；但「合法授权已核实可播放数量 = 0」「默认配置现代中文商业可播 = 0」「A 类 = 0」「稳定无损 = 0」均未达成，合法授权维度实为 NO-GO。技术可播放 ≠ 合法授权。

## 4. Android 真机与大陆网络：NOT_RUN / RESOURCE_BLOCKED

- adb 设备列表为空、无 Android 实体机；仅企业有线以太网 + 本地代理 `127.0.0.1:7897`，无中国大陆家庭 Wi-Fi、无真实 SIM 移动数据；无听音人员、无测试电视。
- D2 16 项、D3 家庭 Wi-Fi、D4 移动数据全部 RESOURCE_BLOCKED/NOT_RUN；不宣布真机通过，不把代理写成大陆直连，不把 HTTP 200/播放器 READY 冒充实际出声。
- 200 首固定测试集原样保留（SHA-256 一致），未删失败样本、未改成功标准、未重挑易播歌曲。

## 5. 投屏与电视歌词：NOT_RUN / 安全架构原型 PASS

- 无任何真实电视/音响设备，12 项真机验收 NOT_RUN，**不宣布电视兼容性 GO**。
- 现有 DLNA 音频投屏不能满足电视同步歌词，且发现真实缺陷：`isStopped` 合并 `STOPPED`/`NO_MEDIA`，`inspectRenderer` 在 `rendererStarted=true` 后把格式不支持/读流失败误判为正常播完并推进队列（如实记录，本阶段未改现有 CastController）。
- 新增 `:feature:cast` 电视歌词临时会话安全架构原型（临时会话授权与过期、一次性 token、白名单路径、拒绝代理/敏感载荷、不伪造逐字歌词、不启动网络监听），17 项新增单测通过；P95 同步误差 ≤500ms、30 分钟稳定性、切歌刷新等真机指标 NOT_RUN。

## 6. 个人音乐库：PARTIAL / 闭环 NO-GO

- 功能点状代码与 Mock 测试覆盖较完整、逐曲下载许可门控正确（UNKNOWN 一律拒绝、在线播放许可 ≠ 下载许可）；但无歌曲级收藏入口与本地存储、歌单 URI 正则拒绝含连字符 providerId（K6.x 多数中文来源无法入单）、可下载曲目仅 `music-downloader-v6-legal` 公有领域馆藏、无 Android 仪器与真机端到端测试。
- 家庭用户闭环「在线搜索播放 → 收藏 → 建歌单 → 下载允许歌曲 → 断网 → 重启 → 播放本地/离线」**代码侧即不可闭合、真机 NOT_RUN**。

## 7. 整体产品验收：NO-GO

13.6 要求 10 项条件同时满足。当前逐项：
1. 安装后无需技术配置 — **否**（默认 17 源下现代中文商业流行真实可播 0，需手动开启 B 类上游）
2. 足够多的合法中文歌曲完整播放 — **否**（A 类 0、合法已核实可播 0）
3. 歌曲身份可靠 — 部分（技术严格命中 89.5%）
4. 多源回退有效 — 部分（技术口径 85.0% ≥2 线路，但默认无有效可播候选）
5. 中国大陆 Wi-Fi 与移动数据验证 — **NOT_RUN**
6. Android 真正出声 — **NOT_RUN**
7. 个人音乐库闭环 — **否**
8. 电视与音响投屏真实验证 — **NOT_RUN**
9. 电视歌词同步可用 — **否**（仅安全架构原型）
10. 音质标签有可靠证据 — 部分（保守声明正确，稳定无损 0）

**整体产品 NO-GO。**

## 8. 最终必须回答的 12 问

1. **默认音源究竟是 17 个还是 19 个？** **17 个**（`DEFAULT_ENABLED_PROVIDER_IDS`，测试精确断言）；默认排序 21、注册 27、注册但默认关闭 10；Android `assets/providers.json` 的 3 个为陈旧未读取配置。K6.20 报告的「19」是 K6.10 移除 `yiyin-chinesepop`、`xinghai-historical` 后沿袭旧数字的历史报告错误，已勘误、不改代码与历史报告。
2. **是否找到真正合法的现代中文音乐曲库？** **否（A 类 0）**。35 候选逐项版权审计（A 0 / B 2 / C 14 / D 8 / E 11）；Wikimedia Commons、Internet Archive、12134 国风音乐许可清晰度达 A 级但受现代中文流行≈0 与大陆直连不可达限制综合非 A；五大平台中唯一官方明示第三方 App 正版完整在线播放的「酷狗曲库开放组件 SDK」属 C 类（需商务签约、按量付费）。未为凑数降低授权标准。
3. **普通用户安装后能直接播放多少首合法中文歌曲？** **0 首**（现代中文商业流行，默认 17 源零配置口径）。K6.20 的 176/200 是手动开启 5 个默认关闭 B 类上游、经代理桌面探测的技术口径，非合法授权、非默认、非真机出声。
4. **搜索到但无法播放的问题是否减少？** 相对 K6.20 **无新增实测改善**（200 首测试集沿用 K6.20 技术数据，K6.21 未重跑技术探测）；默认体验下现代中文商业流行仍不可完整播放；搜索成功 ≠ 完整播放 ≠ 合法授权。
5. **五个技术上可取流的上游是否足够可靠？** **否**。5 个全为无公开条款 B 类、默认不启用；原有两个上游稳定性未改善（gdstudio 429 22.6%、vkeys 风控 53.6%）；改善来自新增上游与多线路回退，且依赖经代理桌面探测。
6. **中国大陆家庭网络是否可以稳定播放？** **NOT_RUN / RESOURCE_BLOCKED**。本机仅企业有线以太网 + 代理，无中国大陆家庭 Wi-Fi 与移动数据，未做也不得冒充大陆直连实测。
7. **Android 是否真正通过听音验收？** **否，NOT_RUN / RESOURCE_BLOCKED**。adb 设备列表为空、无实体机、无听音人员、无实际扬声器出声证据。
8. **DLNA 在多少种电视和音响上实际可用？** **0 种真实验证**（无真实电视/音响，全部 NOT_RUN）；且审计发现现有 DLNA 失败分类会把格式不支持/读流失败误判为正常播完并错误推进队列的真实缺陷。
9. **电视同步歌词是否真正实现？** **否**。仅完成 `:feature:cast` 内不启动网络监听的临时会话安全架构原型（17 项 JVM 单测 PASS），未接入真实 HTTP 层与电视浏览器；P95 同步误差、30 分钟稳定性、切歌刷新等真机指标 NOT_RUN，不宣布电视兼容性 GO。
10. **收藏、歌单、历史、下载和离线是否形成闭环？** **否**。收藏无歌曲级入口与本地存储；歌单 URI 正则拒绝含连字符 providerId 使 K6.x 多数来源无法入单；历史不跨来源归并；逐曲许可门控正确但仅 `music-downloader-v6-legal` 公有领域曲目可下载；真机端到端全项 NOT_RUN。
11. **是否有可持续复现的无损音源？** **否**。沿用 K6.20：批量稳定无损 0、vkeys q10 单样本 `LOSSLESS_VERIFIED` 不可复现；H3 无损增强不阻塞基本播放（先原音源，最多等 10s 回退），但播放期增强不受 `losslessPrefetchWifiOnly` 约束，移动网络存在额外流量与首播延迟。
12. **距离普通家庭用户安装即用还剩下哪些阻塞？** ① A 类合法现代中文曲库（根本瓶颈，需商务签约或自有合法授权）；② 零配置默认体验（只有 A 类可进默认启用）；③ Android 真机 + 中国大陆家庭 Wi-Fi/移动数据 + 听音人员验收；④ 真实电视/音响投屏与 DLNA 失败分类修复；⑤ 电视歌词原型接入平台安全随机源与宿主 HTTP 绑定并做真机 30 分钟同步验证；⑥ 歌曲级收藏 + 歌单 URI 正则修复 + 真机端到端；⑦ 歌词来源扩展与多维身份匹配；⑧ 可持续复现无损 provenance 与 H3 移动流量缝隙修复。

## 9. 最终判定

- **工程 GO**
- **曲库 PARTIAL**（技术覆盖延续 K6.20；合法授权维度 NO-GO）
- **Android 真机 / 大陆网络 / 投屏与电视歌词 / 个人音乐库闭环：NOT_RUN 或 NO-GO**
- **整体产品 NO-GO**
