# K6.10 · Git 提交、HEAD、master 对照与工作区状态

## 1. 基线（提交前）

- 分支：`work/android-community-discovery`
- K6.9 远端/本地基线：`66c6c42a8fc937e984728328edf644bd5156f53b`
- master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（本阶段未修改、未合并、未推送）

## 2. 提交前状态

- 未提交改动：K6.10 代码、测试、脚本、原始证据与报告。
- 报告：`docs/k6-10-*.zh-CN.md` 共 11 份（含目标矩阵与本文提交状态报告）。
- 全量验收 `scripts/k6-10-acceptance.sh` 最终 `EXIT=0`；3,226 testcase，0 failures / 0 errors / 0 skipped。
- 未执行真机、模拟器、adb、设备抓包、设备网络切换或中国大陆网络验收。

## 3. 提交记录

| 项目 | 值 |
|---|---|
| K6.10 代码/测试/脚本/证据/报告提交 | `2a3d26d4c2ab9897a8568ad7d327ae3b58b3cef7`（87 文件，+11,035/-322） |
| K6.10 SHA 回填提交 | `5a83de3ee67b72a60f1550ffcbf9e1527ec637fe` |
| 远端 `work/android-community-discovery` | `5a83de3ee67b72a60f1550ffcbf9e1527ec637fe`（与本地 HEAD 一致，只推送工作分支） |
| 远端 `master` | `fc05530c09966dedacb413168a1dc6fda0d3afe1`（未推送、未合并、未修改） |
| 工作区 | 最终提交后 `git status --short` 为空 |

K6.10 主体提交包含：IA 权利准入模型（CC0/PDM/CC BY 分离、RightsEvidence、V6 逐曲下载许可）、播放 GET 逐跳重定向校验与固定最终地址、429 限流分类、忆音/星海 PARTIAL 与默认降权、V6 下载落盘闭环、墨澜调查证据、中文真实指标 17 查询、验收脚本与 11 份交付报告。

## 4. 推送纪律

- 只推送 `work/android-community-discovery`；
- 不推送、不合并、不修改 `master`；
- 推送前核对工作区、HEAD、master 基线；
- 使用已验证的本机代理 `127.0.0.1:7897` 推送。
- GCM 在本机缓存了两个 GitHub 账户（`miaohongyun` 与 `x-access-token`），非交互环境无法弹出选择框；推送时显式使用 `https://miaohongyun@github.com/...` 指定账户后成功，未新建或导出任何凭据。

## 5. 边界

本阶段未执行任何设备或中国大陆网络测试；所有真实网络证据为桌面 + 本机代理 `127.0.0.1:7897` + 本机 ffmpeg，详见 `k6-10-test-and-build-report.zh-CN.md`。
