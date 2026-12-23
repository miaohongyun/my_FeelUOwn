# K6.21 基线与现有架构完整审计报告（K6.21-A）

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20 已推送）；master `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动。
- 证据：`docs/evidence/k6-21/git-baseline.json`、`default-provider-inventory.json`、`17-19-discrepancy-audit.json`。
- 唯一评价标准：普通中国大陆家庭用户安装后能否直接搜索中文歌曲并稳定听到完整歌曲。

## 1. A1 Git 状态与交付完整性

| 核查项 | 结果 | 依据 |
|---|---|---|
| 分支与 HEAD | `work/android-community-discovery` = `05a5754` | 本地 `git rev-parse HEAD` |
| 远端最新 HEAD | `05a5754`，与本地一致 | `git ls-remote`（经代理 `127.0.0.1:7897`） |
| master | `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动、未合并、未推送 | `git rev-parse` |
| 工作区 | clean | `git status --short` 为空 |
| K6.20 提交历史 | `05a5754 feat(k6-20)` 位于 `69fd691 feat(k6-19)` 之上 | `git log --oneline -4` |
| K6.20 报告与证据 | 12 份 `docs/k6-20-*.zh-CN.md` + 23 份 `docs/evidence/k6-20/`（含 `manifest.json`） | 目录核验 |
| manifest 完整性 | 34 项 SHA-256 全部一致，0 不匹配 | Python 逐项复算 |
| 编译状态 | K6.20 已通过 Desktop/Android/iOS 编译、Lint 0 error/42 warning、Debug/Release APK 构建与 v2 签名校验 | `docs/evidence/k6-20/automated-regression-summary.txt`、`build-report.txt`；K6.21 全量回归见 G 阶段 |

K6.20 manifest 的 `gitHead` 为 `69fd691`，符合其生成时点（K6.20 交付提交前），并非错误。历史 K6.18/K6.19/K6.20 报告与证据均保持原样，未覆盖、未回写。

## 2. A3 架构约束核查

- Gradle 模块共 38 个，含 K6.20 新增的 `:provider:publicweb`；K6.21 阶段不新增 Gradle 模块。
- 依赖方向保持既有分层（`core:model` / `playback:api` / `playback:runtime` / `feature:*` / `provider:*` / `shared` / 平台 App）。
- 未重新引入万能 Repository 或万能 Controller；未把业务逻辑塞入 shared；未为了快速实现破坏依赖方向。
- K6.21 唯一计划内的生产代码改动为任务 E3 电视歌词会话安全原型，落在既有 `:feature:cast` 模块内，沿用既有 Feature/Provider/Playback 与平台适配器边界。

## 3. 历史报告勘误（K6.20「默认 19」→ 实际 17）

**这是本阶段最重要的发现，按任务书纪律通过新勘误记录处理，不修改历史报告，也不修改代码。**

- K6.20 `k6-20-final-acceptance.zh-CN.md`（第 37、56 行）与 `k6-20-overview.zh-CN.md`（第 106 行）出现「默认开启的 19 个既有来源」表述。
- 实际代码 `AppSettingsContracts.kt:267` 的 `DEFAULT_ENABLED_PROVIDER_IDS` 为 **17 个 ID**，`DefaultProviderConfigurationTest.kt:9` 精确断言 17 个；默认排序 `DEFAULT_PROVIDER_ORDER_IDS` 为 21 个。
- 差异 2 个为 `yiyin-chinesepop`、`xinghai-historical`：K6.10 依据新权利准入规则，因真实可播放为 0，从新安装默认启用集中移除，但保留 Provider、默认顺序与 v5 迁移常量，老用户既有配置不改写（见 `AppSettingsContracts.kt:281-284`）。
- 该「19」为沿袭 K6.9 时代旧数字的报告表述错误，自 K6.10 起代码即为 17。
- 影响评估：对 K6.20 「默认体验未改变 / 现代中文流行真实可播放仍为 0 / 整体产品 NO-GO」的实质结论**无影响**，仅默认来源计数需更正为 17。

详见 `docs/k6-21-default-provider-audit.zh-CN.md` 与 `docs/evidence/k6-21/17-19-discrepancy-audit.json`。

## 4. 阶段结论

- Git 基线、交付完整性、manifest、架构约束：**PASS**。
- 默认来源计数勘误已正式记录，代码与历史报告均未改动。
- 进入任务 B / C / D / E / F / G 并行专项，A 阶段不产出生产代码提交。
