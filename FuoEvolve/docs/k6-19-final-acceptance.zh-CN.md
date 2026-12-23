# K6.19 最终验收报告：星澜与全豆要首批接入、中文曲库覆盖提升专项

## 1. 阶段性质与基线

K6.19《星澜与全豆要首批接入、中文曲库覆盖提升专项》以终极目标为唯一产品标准：**中国大陆普通用户安装 App 后，不需要自己寻找音源脚本、配置服务器或研究技术参数，就能直接搜索自己想听的中文歌曲，并尽可能稳定地播放；在有可靠音源的情况下，提供真实可核实的高音质选择。**

- 工作分支：`work/android-community-discovery`
- 基线 HEAD：`5100a44d276368a12e2533c38161d88d1303ccf6`（K6.18 已推送，未修改/未合并/未推送 master `fc05530c…`）
- K6.18 报告及证据保持不变；本阶段按任务边界不等待真机条件，使用自动化测试、Mock 网络、真实公开接口探测、桌面流验证推进
- 新增内容：两个独立适配器 KMP 模块 + 统一聚合底座 + 注册与能力声明 + 单测 + 6 份报告 + 证据清单

## 2. 任务完成情况（A–E + 交付）

| 任务 | 内容 | 状态 | 依据 |
| --- | --- | --- | --- |
| A1 | 固定开发基线 | **PASS** | 从 `5100a44d…` 开始，工作区起始 clean，master 未动，K6.18 报告与证据不变 |
| A2 | 盘点现有接入架构并成图 | **PASS** | `docs/k6-19-architecture.zh-CN.md`：架构图 + 模块边界/接口契约/生产依赖/测试入口，不重复实现统一曲库与播放器 |
| B1–B4 | 星澜专项审计与合规接入 | **PASS（合规部分）** | `docs/k6-19-stellarwave-audit.zh-CN.md` + `provider/stellarwave`（`StellarWaveBackends.kt` / `StellarWaveProvider.kt` + 单测）；20+ 后端逐项台账，仅 2 个合规后端进入调度 |
| C1–C4 | 全豆要专项审计与合规接入 | **PASS（合规部分）** | `docs/k6-19-quandouya-audit.zh-CN.md` + `provider/quandouya`（`QuandouyaSourceChain.kt` / `QuandouyaProvider.kt` + 单测）；10 路来源链拆解，高风险路径全部隔离，仅 1 个合规后端 |
| D1–D3 | 统一后端模型、调度与网络安全 | **PASS** | `docs/k6-19-unified-scheduler-security.zh-CN.md` + `provider/runtime/.../aggregate/`（5 文件）+ `AggregateSchedulerTest.kt`；未改动全局网络策略 |
| E1 | 建立 ≥100 条固定中文测试集 | **PASS** | `docs/evidence/k6-19/chinese-query-set.csv`（112 条，含预期身份/歌手/版本） |
| E2 | 搜索与播放分开评价（9 项记录点） | **PASS（实测完成，结果未达标）** | `coverage-cases.csv` 112 行；搜索身份命中 92/112，真实流校验 57/112，逐条失败分类 |
| E3 | 统一对照与有效独立来源去重 | **PASS** | `coverage-summary.json`：星澜/全豆要共享 `gdstudio-api-php` 去重，有效独立播放上游 = 2 |
| E4 | 质量证据分级 | **PASS（严格分级）** | `coverage-summary.json` + `stream-decode-evidence.json`：57 条 `STREAM_VERIFIED`、对照曲 3 样本 `DECODE_VERIFIED`、0 条 `LOSSLESS_VERIFIED` |
| 交付 | 自动化回归、报告、证据、清单 | **PASS** | 616 套件 / 3,688 用例 0 失败；Lint 0 error / 42 warning；6 份报告 + `docs/evidence/k6-19/` + `manifest.json` |

## 3. 最终状态表（严格分开判断）

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| Android 工程与自动化测试 | **GO** | `allTests` + `:androidApp:testDebugUnitTest` + `ciArchitectureCheck` + `ciAndroidTest` + `assembleDebug` BUILD SUCCESSFUL；616 套件 3,688 用例 0 失败/错误/跳过；Lint 0 error / 42 warning；跨 iOS/Android/Desktop 目标编译通过 |
| 星澜与全豆要合规接入 | **GO（接入层面）** | 两个独立 KMP 模块进入生产组合根注册，各自台账/工厂/诊断，统一调度底座 + 网络安全策略；默认关闭，不抢占用户设置；Mock 与真实探测均通过 |
| 中文曲库搜索能力 | **PARTIAL** | 112 条查询四平台公开搜索 100% 返回，92 条（82.1%）严格身份命中；歌手/专辑型与严格版本门禁场景仍有 20 条未命中 |
| 中文曲库真实完整播放稳定性 | **NO-GO** | 仅 57/112（50.9%）通过真实 Range 流校验，且全部依赖 `vkeys-api` 单一上游；`gdstudio-api-php` 批量 0 成功（521/429）；`vkeys-api` 34 条被风控拒绝；有效独立上游仅 2 个 |
| 真实可核实高音质 | **NO-GO** | 对照曲 flac 仅记 `DECODE_VERIFIED` + `LOSSLESS_FORMAT_ONLY`，无 `LOSSLESS_VERIFIED`；高音质档位触发风控，仅 320k mp3 稳定 |
| Android 真机出声验收 | **NOT_RUN（继承 K6.18 BLOCKED）** | 本阶段按边界不要求真机；桌面真实网络证据不是真机出声验收 |
| 中国大陆手机网络 | **NOT_RUN（继承 K6.18 BLOCKED）** | 本机经代理出网，非中国大陆手机网络直连 |
| **整体产品** | **NO-GO** | 中文现代流行稳定完整播放仍 ~50.9% 且单点依赖，真实高音质无可靠来源；**不能宣布产品 GO，也不能宣布可正式分发** |

## 4. 核心问题回答

> **中国大陆普通用户安装 FuoEvolve 后，能否直接搜索自己想听的中文歌曲，并尽可能稳定地播放完整歌曲？**

**部分做到「搜得到」，但「稳定听到完整歌曲」仍未达成。**

1. **接入完成度**：星澜与全豆要已不是文档登记或候选状态，而是各自拥有独立模块、逐后端合规台账、独立工厂与诊断轨迹的实际接入；统一调度器实现了有界并发、超时隔离、in-flight 合并、连续失败冷却与搜索/播放分离评价；两个新 Provider 只注册、默认关闭、不绕过用户设置，网络安全策略未放宽。
2. **真实数据**：112 条固定中文查询，搜索身份命中 92 条（82.1%），真实 Range 音频流校验通过 57 条（50.9%）；固定对照曲「平凡之路」3 个完整曲目样本 `ffmpeg` 全流解码通过。
3. **为什么仍是 NO-GO**：区分「接入项目的合规可用部分」与「原脚本中的全部代码」后，真正可无凭据接入的只有 2 个底层 API（去重后），且批量实测 `gdstudio-api-php` 全程 521/429 不可用、`vkeys-api` 近半触发风控。用户搜到歌却约一半听不到，且单点依赖。这不是再加几个适配器能解决的问题，根本缺口是**面向现代中文流行曲库的合法开放授权来源**。
4. **不越界声明**：本阶段未声称 Android 真机出声验收，未把 HTTP 200/206、播放器 READY 或返回一个 URL 当播放成功，未把试听当完整曲目，未把 `flac`/`hires`/`master` 字符串当真实无损，未放宽 TLS/SSRF/重定向/私有 IP/敏感日志策略，未复制脚本内嵌凭据或会员绕过路径。

## 5. 验证分层

| 层级 | 结论 | 说明 |
| --- | --- | --- |
| 工程编译与自动化 | PASS | 616 套件 3,688 用例 0 失败；Lint 0 error / 42 warning；跨目标编译通过 |
| Mock 网络契约 | PASS | 调度器、URL 安全、星澜/全豆要合规路径、注册与能力声明均有单测覆盖 |
| 真实公开接口探测 | PARTIAL | 搜索四平台 100% 可用；播放上游 2 个合规 API，批量稳定性差 |
| 真实音频流与解码 | PARTIAL | 57 条 `STREAM_VERIFIED`；对照曲 3 样本 `DECODE_VERIFIED`；无 `LOSSLESS_VERIFIED` |
| Android 真机与大陆网络 | NOT_RUN | 继承 K6.18 BLOCKED；本阶段不声称完成 |

## 6. 后续解除 NO-GO 所需条件

1. 自有合法授权的现代中文流行曲库，或正规开放授权的高质量中文音乐来源（不依赖无凭据第三方聚合接口的稳定性）。
2. 真实可核实的高音质来源与 provenance 证据，才能达到 `LOSSLESS_VERIFIED`。
3. 在具备 Android 真机、中国大陆手机网络与合法测试素材的环境补跑 K6.18 与 K6.19 的真机用例。
4. 墨澜 `molan` 仍需自有 Freesound/Smithsonian API Key 或新授权目录（本阶段未涉及）。
