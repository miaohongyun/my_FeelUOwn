# K6.21 总览：普通家庭开箱体验、合法中文曲库准入、真机网络验收与电视歌词闭环

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；基线 HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20 已推送）；master `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动。
- 唯一评价标准：**普通中国大陆家庭用户安装后能否直接搜索中文歌曲并稳定听到完整、合法授权的歌曲**；不是代码看起来完成。
- 报告集（14 份）：`k6-21-overview`、`k6-21-baseline-audit`、`k6-21-default-provider-audit`、`k6-21-licensed-chinese-catalog`、`k6-21-official-platform-integration`、`k6-21-zero-config-experience`、`k6-21-android-mainland-acceptance`、`k6-21-cast-real-device-acceptance`、`k6-21-tv-lyrics-architecture`、`k6-21-personal-library-e2e`、`k6-21-lyrics-quality`、`k6-21-quality-provenance`、`k6-21-security-review`、`k6-21-final-acceptance`；证据 `docs/evidence/k6-21/`（含 `manifest.json`）。

## 1. 一句话结论

**工程 GO；曲库 PARTIAL（技术覆盖延续 K6.20，但合法授权维度 NO-GO：A 类合规现代中文来源 0、默认启用 0）；整体产品 NO-GO。**

本阶段把「把技术能力转化为普通用户可用产品能力」作为核心，逐项核查后确认：默认音源实为 17（非 K6.20 误写的 19），合法 A 类现代中文曲库仍为 0，普通用户零配置下现代中文商业流行真实可播放仍为 0；Android 真机、中国大陆家庭 Wi-Fi/移动数据、真实电视与听音人员全部 RESOURCE_BLOCKED/NOT_RUN；个人音乐库闭环在代码侧即不成立、真机端到端全项 NOT_RUN。唯一生产代码产出为 `:feature:cast` 内不启动网络监听的电视歌词安全架构原型（17 项新增单测通过），不宣布电视兼容性 GO。

## 2. 关键事实与勘误

| 主题 | 结论 | 依据报告 |
|---|---|---|
| 默认音源数量 | **17 个**（新安装），默认排序 21、编译期注册 27、注册但默认关闭 10；Android `assets/providers.json` 的 3 个为陈旧未读取配置 | `k6-21-default-provider-audit`、`17-19-discrepancy-audit.json` |
| K6.20「19」勘误 | K6.10 已因真实可播放 0 移除 `yiyin-chinesepop`、`xinghai-historical`；K6.20 报告「19」为历史报告错误，**不改历史报告与代码**，以本勘误记录为准 | `k6-21-baseline-audit` 第 3 节 |
| 用户关闭状态 | `migrateProviderDefaults` 尊重 `userControlled` 与 `userDisabledProviderIds`，显式关闭不被迁移/更新重新启用；聚合调度器对用户关闭后端永不复活 | `k6-21-default-provider-audit` |
| A 类合规来源 | **0 个**。35 候选逐项版权审计（A 0 / B 2 / C 14 / D 8 / E 11），未凑数；Wikimedia Commons / Internet Archive / 12134 国风音乐许可清晰度达 A 级但受现代中文流行≈0 与大陆直连不可达限制综合非 A | `k6-21-licensed-chinese-catalog`、`copyright-admission-ledger.json` |
| 五大商业平台 | 均有官方合作入口，但为企业签约/按量付费/用户账号授权；唯一官方明示第三方 App 正版完整在线播放的是「酷狗曲库开放组件 SDK」（C 类，需客户经理签约）；**官方搜索链接 ≠ 第三方完整播放权限** | `k6-21-official-platform-integration`、`official-platform-survey.json` |
| 零配置体验 | **NO-GO**。默认 17 源不含任何可解析现代中文商业流行的 A 类来源；K6.20 的 176/200 依赖 5 个默认关闭的 B 类上游与经代理桌面探测 | `k6-21-zero-config-experience` |
| 真机与大陆网络 | **RESOURCE_BLOCKED / NOT_RUN**。adb 空、企业有线以太网 + 代理（127.0.0.1:7897）、无 Wi-Fi/SIM/听音人员/测试电视；200 首测试集原样保留 | `k6-21-android-mainland-acceptance`、`android-device-info.json` |
| 投屏与电视歌词 | 现有 DLNA 音频投屏 ≠ 电视同步歌词，且存在「格式不支持/读流失败误判为正常播完并推进队列」真实缺陷；新增 `:feature:cast` 电视歌词安全架构原型 PASS（17 项新增单测），**真机/电视兼容性 NOT_RUN、不宣布 GO** | `k6-21-cast-real-device-acceptance`、`k6-21-tv-lyrics-architecture` |
| 个人音乐库 | **未形成闭环**。无歌曲级收藏入口与本地存储；歌单 URI 正则拒绝含连字符 providerId（K6.x 多数来源无法入单）；逐曲许可门控正确但仅 `music-downloader-v6-legal` 公有领域曲目可下载；真机端到端全项 NOT_RUN | `k6-21-personal-library-e2e` |
| 歌词质量 | 解析/渲染与人工关联保护较完整（PARTIAL），但原生歌词仅 netease/qqmusic/ytmusic 三家，关联搜索白名单仅此三家；候选匹配仅按标题、无版本/专辑/时长评分；不伪造逐字歌词 | `k6-21-lyrics-quality` |
| 音质与无损 | 沿用 K6.20 保守证据：批量稳定无损 0、vkeys q10 单样本 `LOSSLESS_VERIFIED` 不可复现；H3 无损增强**不阻塞基本播放**（先解析原音源，最多等 10s 回退），但播放期增强不受 `losslessPrefetchWifiOnly` 约束，移动网络存在额外流量与首播延迟 | `k6-21-quality-provenance`、`lossless-enhance-audit.json` |
| 安全与合规 | **PASS**。未放宽 TLS/SSRF/明文 HTTP；电视歌词原型临时会话授权与过期、白名单路径、拒绝代理/敏感载荷、不启动网络监听；最终脱敏扫描 0 真实客户端敏感命中 | `k6-21-security-review` |

## 3. 工程回归与构建

| 项目 | 结果 | 证据 |
|---|---|---|
| 全量回归命令 | `allTests :androidApp:testDebugUnitTest ciArchitectureCheck ciAndroidTest :androidApp:assembleDebug` → `BUILD SUCCESSFUL in 8m 55s`（EXIT=0） | `docs/evidence/k6-21/automated-regression.log` |
| JUnit XML 计数 | **624 套件 / 3754 用例 / 0 失败 / 0 错误 / 0 跳过**（较 K6.20 620/3720 净增 4 套件 / 34 用例 = 新增 17 项测试在 desktopTest 与 testAndroidHostTest 各执行一次） | `build/test-results/**` |
| 新增测试实际执行 | `:feature:cast:desktopTest --rerun` 实际执行 `BUILD SUCCESSFUL`（`TvLyricsSessionTest` 13 + `TvLyricsSnapshotTest` 4 = 17 项新增，既有 49 项回归通过，合计 66 项） | `docs/evidence/k6-21/cast-desktop-test-rerun.log`、`tv-lyrics-prototype-tests.json` |
| 架构与 CI 检查 | `ciArchitectureCheck`、`ciAndroidTest`、`checkCastFeatureBoundaries` 通过 | `automated-regression.log` |
| Android Lint | `BUILD SUCCESSFUL`，0 errors / 42 warnings（与 K6.18–K6.20 持平，均为既有 warning） | `lint-ios-release.log` |
| iOS 编译 | `IosSimulatorArm64` 全量目标通过（含新增 `:feature:cast` 电视歌词原型源码） | `lint-ios-release.log` |
| Release APK | 仓库外测试 keystore 签名 `BUILD SUCCESSFUL in 4m 29s`，10,489,762 bytes，SHA-256 `509b8072…`，apksigner v2 Verifies（非正式发布签名） | `release-signed-build.log`、`build-report.txt` |

工程层面结论：**GO**（自动化测试、Mock 网络与跨目标编译全部 PASS；此为工程结论，不代表用户真实听音）。

## 4. 分项判定

| 维度 | 判定 | 说明 |
|---|---|---|
| 工程（架构边界、测试、设置无回归、安全、电视歌词原型、跨目标编译） | **GO** | 见 `k6-21-final-acceptance` 第 1 节 |
| 曲库（技术覆盖 / 合法授权） | **PARTIAL** | 技术口径沿用 K6.20（200 搜索 200/200、179 严格身份命中、176 完整可播）；但授权已核实的可播放现代中文商业歌曲 0、A 类 0、默认启用 0，合法授权维度 NO-GO |
| Android 真机与大陆网络 | **NOT_RUN / RESOURCE_BLOCKED** | 无实体机、无大陆 Wi-Fi/移动数据、无听音人员 |
| 投屏与电视歌词 | **NOT_RUN / 原型 PASS** | 无真实电视/音响；DLNA 失败分类缺陷已记录未修；安全架构原型 PASS |
| 个人音乐库 | **PARTIAL / 闭环 NO-GO** | 点状代码与 Mock 测试存在、许可门控正确，但代码侧不闭合且真机全项 NOT_RUN |
| 整体产品（10 项条件同时满足） | **NO-GO** | 默认体验、合法中文曲库、真机与大陆网络、家庭闭环、电视与歌词、无损 provenance 均未达成 |

## 5. 解除 NO-GO 的阻塞清单

1. **合法现代中文曲库（最高优先级）**：推进酷狗曲库开放计划等商务签约评估，或自有合法授权曲库 / 正规开放授权来源；A 类 0 是当前根本瓶颈。
2. **零配置默认体验**：只有 A 类来源审计通过才进入默认启用；尊重用户关闭、不覆盖老用户、不静默开启 B 类。
3. **真机与大陆网络验收**：在具备 Android 实体机、中国大陆家庭 Wi-Fi 与真实 SIM、听音人员的环境补跑 D2 16 项 + D3/D4，逐项回填证据。
4. **电视与音响投屏**：修复 DLNA 失败分类误判（区分 `PLAYBACK_COMPLETED`/`FORMAT_UNSUPPORTED`/`URI_FAILED`/`DECODE_FAILED`/`NETWORK_INTERRUPTED`），在真实电视/音响验收；电视歌词原型接入平台安全随机源与宿主 HTTP 绑定后做真机 30 分钟同步稳定性验证。
5. **个人音乐库闭环**：补歌曲级收藏存储与入口、放宽歌单 URI 正则以容纳含连字符 providerId、补 Android 仪器与真机端到端测试。
6. **歌词来源与匹配**：引入合规开放歌词来源并接入非白名单 Provider，使用 `SongVersionMatcher` + `RecordingIdentityMatcher` 做多维评分与版本冲突过滤。
7. **音质与 H3**：修复播放期增强不受 `losslessPrefetchWifiOnly` 约束的缝隙；获取可持续复现的真实无损 provenance。
