# K6.8 · K6.7 代码独立复核与修复报告

## 1. 复核范围与基线

- 工作分支：`work/android-community-discovery`。
- K6.7 代码提交：`05edcbbb528285bf01ba7176fb4aab50cad65077`（41 文件，+5,899/-34）。
- K6.7 SHA 回填提交：`dcd446f4eefce8d9decb1633e32d079b9ababde1`。
- K6.7 基线：`605401b75cc335f3b42bbbdbc29281c3f9db1da7`。
- 远端对照：`master = fc05530c09966dedacb413168a1dc6fda0d3afe1`（未改动、未合并、未推送）。

## 2. P0 推送与确认

按 K6.8 P0 要求，先把 K6.7 两个本地提交推送到工作分支：

```
git push origin work/android-community-discovery
  605401b..dcd446f  work/android-community-discovery -> work/android-community-discovery
```

推送后 `git ls-remote origin` 确认：

| 引用 | SHA | 结论 |
|---|---|---|
| `refs/heads/work/android-community-discovery` | `dcd446f4eefce8d9decb1633e32d079b9ababde1` | 与要求一致 |
| `refs/heads/master` | `fc05530c09966dedacb413168a1dc6fda0d3afe1` | 未改动 |

**未推送或合并 master。**

## 3. 41 文件变更内容核对

提交 1（40 文件 + 文档）：新增 5 个 K6.7 Provider 源文件（IA/Commons/Incompetech/OMA/Openverse 对应 Catalog API 与 Provider）、共享中文查询与 HTTP 支持、K67TargetProgressMatrix、9 份测试、验收脚本、生产注册与默认配置；提交 2（2 文件）：SHA 回填文档与测试报告索引。逐项核对结论：

- **新增 Provider 完整实现**：每个都有独立 ID、真实公开接口、播放前重取、失败分类、来源身份标签、逐曲许可映射、下载 UNKNOWN 门禁。无空壳、无复制换名。
- **生产注册**：`ProviderComposition.factories()` 依次含 4 个 K6.7 新工厂与 Openverse（仅注册）。
- **默认启用与 v4 迁移**：`DEFAULT_ENABLED_PROVIDER_IDS` 15 个、`DEFAULT_PROVIDER_ORDER_IDS` 17 个、`CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION = 4`、`PROVIDER_DEFAULTS_ADDED_IN_V4` 四个新源；分段迁移与 LEGACY 集合一致。
- **15 个默认 Provider 全部有实现**：逐一核对 `ProviderComposition` 工厂映射，15 个默认 ID 均能在生产组合中找到对应工厂（含 netease/qqmusic/bilibili/modeb/jamendo 与 10 个独立替代源）。
- **准入恒空语义**：`CommunityAdmissionLedger.defaultEligibleIds()` 只筛 `DEFAULT_ELIGIBLE` 状态（13 条历史候选账本中无此状态）；`DefaultEligibilityEvaluator.defaultExecutableIds()` 只从 13 候选评估。二者与独立生产 Provider 完全解耦，不会误伤已默认启用的开放曲库来源。
- **播放/下载许可**：4 个新 Provider 均 `playLicense` 依据逐条 CC/公有领域判定，`downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`、`platformDownloadAllowed=false`。生产代码中不存在任何 `downloadLicense=true` 的在线 Provider。
- **UA/Referer/重定向/Range/超时/错误**：IA 与 Commons 搜索/重取/音频 payload 均带显式 `User-Agent`（修复默认 Java UA 导致的 403）；`fetchCommunityText` 有界读取、超时归类 Network、非 2xx/超大响应归类 Upstream、取消原样上抛；`resolve` 有有限重试（2 次、250ms）。

## 4. 认知问题纠正（P0 要求）

| 错误认知 | 正确结论 |
|---|---|
| `DEFAULT_ENABLED` = 大陆网络已验证 | 仅代表通过本机桌面验收；IA/Commons 为代理证据（remote=127.0.0.1），大陆网络未验收 |
| `DEFAULT_ENABLED` = 主流中文歌曲覆盖 | K6.7 新增源均为民族器乐/历史录音/素材，**不含主流中文流行人声**（见本报告第 5 节与本阶段 P1） |
| `downloadLicense=false` 可能被绕过 | 生产与测试均无在线源放行下载；下载门禁在 `TrackLicense` 单点判定，默认拒绝 |
| 代理成功 = 大陆直连成功 | 严格区分，报告统一标注 `[PROXY] remote=127.0.0.1` |
| Openverse 空结果 = 接入成功 | Openverse 仅注册、不默认启用，如实记录 `result_count=0` 与 429 |
| 15 个 Provider = 13 目标全部完成 | K6.7 矩阵仅 8 目标 DEFAULT_ENABLED，5 目标 NOT_IMPLEMENTED；Provider 数 ≠ 目标数 |

## 5. 复核发现的真实缺口与修复

复核未发现 K6.7 代码缺陷（P0 基线全量测试 2,694 用例 0 失败 0 错误）。但复核确认了一个**产品能力缺口**并作为 K6.8 P1 修复：

- 现有 `changqing-internetarchive` 的 `CHINESE_MUSIC_CONTEXT` 只含 Mandopop/C-pop（缺 Cantopop），且查询只匹配 title/subject、不匹配 creator。
- 实测现有生产查询搜「余生」「王菲」「青花瓷」**全部 0 命中**，仅「校園民歌」有 1 条。
- 而带明确 CC 许可的中文流行确实存在（王菲 CC BY-NC-ND 4.0、彭羚 CC BY-NC-ND、《余生》CC BY 4.0），只是未被现有检索覆盖。
- K6.8 以独立 Provider（忆音替代）补齐这一能力，见长青中文曲库调查与覆盖报告。

## 6. 结论

K6.7 代码通过独立复核：推送成功、远端 HEAD 一致、41 文件变更合规、生产注册/默认配置/迁移/许可/网络处理均符合安全边界，无需回滚或修复历史代码。本阶段在其基线上新增能力，不放宽任何历史准入或下载门禁。
