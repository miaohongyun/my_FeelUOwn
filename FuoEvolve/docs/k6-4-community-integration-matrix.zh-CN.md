# K6.4 社区音源独立接入调查与 13 项路线矩阵

> 阶段：K6.4 / C、D
> 工作分支：`work/android-community-discovery`
> 基线：`80ccbfc7cebba4eb91a1629b170564a67c4e950f`（K6.3 完成点）
> 取证日期：2026-12-16
> 性质：取证、静态审计与路线判断；**不是准入批准，不代表可播放**。

## 1. 本阶段结论

K6.4 对星澜、墨澜做了二次取证和完整静态审计，并对其余 10 项做了二次公开检索。状态变化只有一项：

| 项 | K6.3 | K6.4 | 依据 |
|---|---|---|---|
| 墨澜 `molan` | `SOURCE_NOT_FOUND` | `STATIC_BLOCKED` | 取得上游 v2.3.6 字节并核对 SHA；完整审计 39,490 处 `_0x`、控制流扁平化、疑似截断 |
| 星澜 `stellarwave` | `STATIC_BLOCKED` | `STATIC_BLOCKED` | v4.0.1 release 完整审计同样 BLOCKED；仓库 LICENSE 修正为 GPL v3，与脚本头 MIT 冲突 |

最终 13 项状态：

| 状态 | 数量 | 候选 |
|---|---:|---|
| `STATIC_BLOCKED` | 8 | 长青、星澜、墨澜、全豆要、LX-玉宁熙、溯音、Fish-Music、V6 |
| `STATIC_NEEDS_REVIEW` | 1 | 忆音 |
| `SOURCE_NOT_FOUND` | 4 | 元力菌、念心、星海、统一音乐源 |
| `DEFAULT_ELIGIBLE` | 0 | 全部候选均不具备 |

`defaultExecutableIds()` 仍为空。没有脚本进入正式信任目录或运行时。

## 2. 取证边界

- 第三方脚本只下载到 `build/k6-4-audit/`，已 gitignore，不入库；
- 只做字节读取、SHA 计算和静态规则匹配，**没有执行任何脚本**；
- 没有放宽 1MB 安装策略；完整审计是离线能力，分块 64 KiB、overlap 1 KiB；
- 脚本里提取出的域名不作为白名单；独立审查目录仍为空；
- 代理下载成功只证明本次取证成功，不能写成中国大陆直连成功；
- 仓库根 LICENSE 不自动等于脚本级授权；脚本头 `@license` 也只是自述；
- 没有把镜像、CSDN、文库、网盘转载当成原作者发布。

## 3. 星澜二次取证

### 3.1 来源与字节

| 项 | 证据 |
|---|---|
| 疑似上游 | `lick563/Xinglan-aggregate-sound-sources` |
| release | `4.0.1` |
| asset | `stellarwave-v4.0.1.js` |
| 字节数 | 73,820 |
| SHA256 | `d44e20b6687e7bcdc9c2f0c1ef9bd9d34f1f73b2fb97a891a26b4e8b174ce369` |
| 与 GitHub release digest | 一致 |
| 本地台账候选 | v4.0.2，SHA `d186346c…870eaf2` |

关键结论：v4.0.1 release asset **不是**本地 v4.0.2 的同字节证据，不能互相替代授权或版本结论。

### 3.2 许可证冲突

K6.3 报告按仓库页信息记为 MIT。K6.4 实测仓库根 `LICENSE` 为：

```text
GNU GENERAL PUBLIC LICENSE Version 3
```

但 v4.0.1 脚本头仍写：

```text
@license MIT
```

两者冲突，不能任选一个当作已取得授权。必须先由上游澄清，且还需脚本级许可与本项目使用方式匹配。

### 3.3 完整静态审计

审计器：`CompleteStaticAudit`，由 `K64CommunityAuditHarness` 在桌面测试中执行。

```text
bytes=73820
chunk_count=2
coverage_percent=100.0
covers_whole_file=true
finding_count=38
block_findings=14
warn_findings=24
match_counts=card-key:11,charcode-build:5,fetch-call:2,
             hardcoded-credential:3,url-concat:1,url-literal:15,xhr:1
host_count=13
reviewed_host_count=0
unreviewed_host_count=13
host_inventory_reliable=false
dynamic_unresolved=true
verdict=BLOCKED
```

实质风险：

- 11 处 `HYW_CARD_KEY` 卡密调用；
- 3 处内嵌凭据，报告只记录脱敏摘要和长度；
- `String.fromCharCode` 构造与 URL 运行时拼接；
- 13 个静态可见域名 / 裸 IP，全部未独立审查；
- 因为动态拼接，静态域名清单不构成完整网络边界。

结论：`STATIC_BLOCKED` 不变。整改只能来自上游明确发布的无卡密、无内嵌凭据、可核对 SHA 版本；不能由我们删几行后自称合规。

## 4. 墨澜二次取证

### 4.1 来源与字节

| 项 | 证据 |
|---|---|
| 疑似上游 | `baiji6/molanyinyueyuan` |
| 仓库 LICENSE | MIT License，Copyright (c) 2026 baiji6 |
| 脚本头 | `@license MIT`，`@homepage https://github.com/baiji6/molanyinyueyuan` |
| 目标版本 | v2.3.6 |
| 下载方式 | GitHub raw，经代理下载成功；无代理直连失败 |
| 字节数 | 583,536，与 GitHub content size 一致 |
| SHA256 | `b6da06bf9a1730c4e579ebc7593949d3abcff4e0c61d4b32bd140adf347286ff` |

结论：K6.3 的 `SOURCE_NOT_FOUND` 已被新字节证据替代。但“代理下载成功”不能写成“中国大陆直连成功”。

### 4.2 完整静态审计

```text
bytes=583536
chunk_count=10
coverage_percent=100.0
covers_whole_file=true
finding_count=203
block_findings=201
warn_findings=2
match_counts=control-flow-flattening:1,obfuscated-identifier:39490,url-literal:1
host_count=1
reviewed_host_count=0
unreviewed_host_count=1
host_inventory_reliable=true
truncation_suspected=true
verdict=BLOCKED
```

解读：

- 39,490 处 `_0x` 混淆 + 控制流扁平化 IIFE；
- 静态可见域名只有注释中的 `github.com`，但混淆字符串表使真实请求域名不可枚举，不能把 `host_inventory_reliable=true` 当成网络边界已查清；
- 括号 / 引号配对检测提示疑似截断。由于 SHA 与 GitHub content size 一致，这不是本地下载截断；审计器只记录疑点，不把它说成已证实的恶意；
- 仓库根 MIT 与脚本头 MIT 仍不足以证明脚本级授权闭环，且静态审计本身已经 BLOCKED。

因此 `molan` 从 `SOURCE_NOT_FOUND` 升级为 `STATIC_BLOCKED`，不是升级为可用。

## 5. 其余 10 项 K6.4 路线

二次检索时间：2026-12-16。检索结果只作为“是否找到原作者发布链”的证据，不作为授权。

| 候选 | K6.4 二次检索结果 | 当前阻塞 | 可行路线 |
|---|---|---|---|
| 元力菌 | 只见公众号线索与 `pdone/lx-music-source` 镜像 README；未见原作者仓库或发布页 | 无可核对作者、版本、SHA、LICENSE | 等上游发布；产品目标可用合法公开接口独立 Provider 替代，但不能称“元力菌已接入” |
| 念心 | 仍只找到镜像中的 v1.0.0；台账为 v1.0.2，版本不一致 | 原作者与 v1.0.2 字节缺失 | 需要原作者发布页 + v1.0.2 完整字节 + SHA + 脚本级许可；否则独立重写 |
| 全豆要 | 只见聚合仓库 / 教程；K6.3 字节含会员绕过与硬编码 Key | 无上游授权；实质静态阻断 | 不复用镜像字节；只能以自有合法后端重写聚合能力 |
| LX-玉宁熙 | 镜像引用 `gitee.com/Myn_1/Mao_Yuna/raw/.../lx-玉宁熙.js`，本次访问仍被拒绝（Access denied） | 上游不可核对；本地字节有字符串表与控制流混淆 | 需可访问原作者仓库、未混淆版本、SHA 与许可；否则独立重写 |
| 星海 | 只见 `pdone` README 作者线索和聚合仓库；未见原作者发布 | 卡密机制未核实；无字节 | 不能复现卡密；等待作者公开无卡密版本或独立替代 |
| 溯音 | 只见镜像条目；未找到竹佀发布页 | 硬编码 API Key；无脚本级授权 | 改为运行时注入自有授权 Key 并重写；禁止内嵌第三方 Key |
| V6 | `@repository` 仍 404；作者 unknown；只见聚合镜像 | 完整扫描 59,199 处 `_0x`、2 处会员绕过；无上游 | 放弃该字节复用；仅保留合法独立 Provider 路线 |
| 忆音 | 仍未见原作者发布页；镜像只有 v1 文件名 | `music.3e0.cn` 控制者与服务端重定向未确认；仅实现 `musicUrl` | 保持 `STATIC_NEEDS_REVIEW`；补齐域名授权、搜索 / 解析 / 音频响应后再评估 |
| 统一音乐源 | 只见 CSDN / 聚合仓库文件名，无可验证作者、版本或发布页 | `SOURCE_NOT_FOUND` | 先补来源；没有原作者与 SHA 不进入审计 |
| Fish-Music | 只见镜像与作者线索；`@homepage` 指向客户端仓库而非音源作者仓库 | 47,587 处 `_0x`；无未混淆版本 | 不做反混淆复用；需上游未混淆版本或独立替代 |

共同结论：这 10 项在 K6.4 都没有达到“可审计 + 可独立实现 + 可默认启用”的门槛。只有长青走了独立合法 Provider 路线，且它也不是这 10 项中的任何一项历史脚本恢复。

## 6. 台账与域名目录变更

本阶段更新的是当前准入台账和域名目录说明，不是历史 K6.2.1 快照：

- `CommunityAdmission.kt`
  - `molan`：`SOURCE_NOT_FOUND` → `STATIC_BLOCKED`；
  - `stellarwave`：保留 `STATIC_BLOCKED`，理由补记 v4.0.1 完整审计与许可证冲突；
- `CommunityDomainAudit.kt`
  - `molan`：从“未取得字节”改为“已取得字节但混淆导致真实请求不可枚举”；
  - `stellarwave`：补记动态拼接使字面量清单不完整；
- `K64CommunityAuditHarness.kt`
  - 两个脚本都只在字节存在时审计；
  - 输出报告与域名清单到 `build/k6-4-audit/`；
  - 断言独立审查目录为空、`defaultEligibleIds()` 为空、`beyondStaticBlockIds()` 为空。

## 7. 审计报告产物

产物在构建目录，不入库：

```text
build/k6-4-audit/k6-4-stellarwave-v4.0.1-complete-report.txt
build/k6-4-audit/k6-4-stellarwave-v4.0.1-hosts.txt
build/k6-4-audit/k6-4-molan-v2.3.6-complete-report.txt
build/k6-4-audit/k6-4-molan-v2.3.6-hosts.txt
```

报告中每条命中带 ruleId、类别、严重级别、字节偏移、脱敏证据和命中字节数；脚本未执行。

## 8. 默认启用规则不变

```text
defaultExecutableIds =
  AdmissionPolicy 全链通过的候选
  ∩ 用户未显式关闭的候选
  ∩ 新来源未违反“用户自定义集合不擅增”规则的候选
  ∩ 平台与 kill-switch 验证通过的候选
```

当前没有 13 项候选进入这条规则。`changqing-independent` 是独立合法 Provider，也不在 `DEFAULT_ENABLED_PROVIDER_IDS` / `DEFAULT_PROVIDER_ORDER_IDS` 中。

## 9. 安全结论

- 没有执行任何第三方脚本；
- 没有把镜像、教程、网盘转载当原作者授权；
- 没有伪造版本、SHA、LICENSE 或真实网络结果；
- 没有把仓库根 LICENSE 自动当脚本级许可；
- 没有把代理下载写成中国大陆直连成功；
- 没有把静态 CLEAN 当可运行（本次两项均为 BLOCKED）；
- 没有放宽安装策略、Gateway、SSRF 或域名白名单；
- 没有修改或合并 `master`；
- 13 项候选仍不可默认启用。

## 11. K6.5 纠正说明

- 13 项历史候选的准入状态与 `defaultExecutableIds()` 为空保持不变；
- 但 K6.4 所述“`changqing-independent` 不在 `DEFAULT_ENABLED_PROVIDER_IDS` / `DEFAULT_PROVIDER_ORDER_IDS`”已被 K6.5 推翻：`changqing-independent` 已改为 Audius 来源并默认启用；
- K6.5 另新增 `stellarwave-independent`（ccMixter）、`yuanli-independent`（open.audio）两个独立替代 Provider 并默认启用，`nianxin-preview`（Apple 30 秒试听）注册但不默认启用；
- 其余 9 个目标在 K6.5 仍未实现，原因见 `docs/k6-5-target-integration-matrix.zh-CN.md`。

## 12. 提交记录

- 代码与主体文档提交：`c5e06b0190b5d39e6d8c6c1159661fa58ab08de6`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
