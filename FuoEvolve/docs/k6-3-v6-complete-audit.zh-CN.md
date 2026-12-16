# K6.3 音乐下载器 V6 完整静态审计报告

> 取证日期：2026-12-16  
> 基线提交：`45691bee2eab38e01ce138683229cdf5be67b20f`  
> 候选：音乐下载器 V6 / `music-downloader-v6`  
> 审计方式：分块静态文本扫描，**未执行脚本、未发真实音乐请求、未播放**。

## 1. 结论摘要

| 项目 | 结果 |
|---|---|
| 文件大小 | 1,822,744 B |
| SHA256 | `4c3db594211ec21b9f7acd226eeb295752e146f3527617c85448540072b46b05` |
| SHA 与台账 | 一致 |
| 分块参数 | 64 KiB/块，1 KiB 重叠 |
| 分块数 | 29 |
| 覆盖字节 | 0 … 1,822,744 |
| 扫描覆盖率 | **100.0%** |
| 结论 | `BLOCKED` |
| 准入状态变化 | `STATIC_NEEDS_REVIEW` → `STATIC_BLOCKED` |
| 默认启用 | 否，`defaultExecutableIds()` 为空 |

**关键变化**：K6.2 / K6.2.1 的“1.82MB 超过 1MB 上限，未逐行审计”是流程缺口；K6.3 已完成全量读取，不能再把“超限”当结论。完整扫描后发现了实质风险。

## 2. 扫描器改动边界

新增 `CompleteStaticAudit`，只用于离线审计：

- 正式 `SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES` 仍为 `1024 * 1024`，没有放宽；
- 安装路径仍按原策略拒绝超限脚本；
- 审计器按块读取整份文本，块间保留 1 KiB 重叠，避免跨块敏感字符串漏检；
- 命中记录包含类别、严重级别、原始字节偏移、脱敏摘要和命中字节数；
- `CLEAN` 不等于可运行、已授权或可默认启用。

## 3. 覆盖率证据

| 指标 | 值 |
|---|---:|
| `chunk_size` | 65,536 B |
| `overlap_size` | 1,024 B |
| `chunk_count` | 29 |
| `first_offset` | 0 |
| `last_offset_exclusive` | 1,822,744 |
| `coverage_percent` | 100.0 |
| `covers_whole_file` | true |
| `sha_match` | true |

报告落盘位置（本地构建产物，不入库）：

- `provider/sourceupdate/build/k6-3-v6-complete-report.txt`
- `provider/sourceupdate/build/k6-3-v6-hosts.txt`

## 4. 逐类扫描覆盖

| 类别 | 规则数 | 匹配总数 | 记录命中 | 覆盖 |
|---|---:|---:|---:|---:|
| STRING | 0 | 0 | 0 | 100% |
| CONTROL_FLOW | 4 | 59,199 | 540 | 100% |
| DYNAMIC_CODE | 6 | 0 | 0 | 100% |
| NETWORK | 5 | 9 | 8 | 100% |
| CREDENTIAL | 1 | 0 | 0 | 100% |
| ACCESS_CONTROL | 2 | 2 | 2 | 100% |
| EXTERNAL_DEPENDENCY | 6 | 0 | 0 | 100% |
| EMBEDDED_RESOURCE | 2 | 0 | 0 | 100% |
| INTEGRITY | 3 | 0 | 1 | 100% |

说明：

- 规则数按类别统计；`CONTROL_FLOW` 的 59,199 次匹配几乎全部是 `_0x` 混淆标识符；
- 每类规则都应用到完整文本，不是只扫开头；
- 零命中表示“规则未命中”，不表示“行为不存在”。

## 5. 实质风险

### 5.1 混淆

- `_0x` 混淆标识符：**59,199 处**；
- 控制流为字符串表 + 壳函数 + `while(!![])` 还原模式；
- 静态无法还原全部运行时字符串，因此无法建立可信的网络与凭据清单。

### 5.2 会员 / 付费权益风险

| 规则 | 偏移 | 脱敏上下文 |
|---|---:|---|
| `membership-bypass` | 1,617,172 | 字符串表中出现 `SVIP` 切片 |
| `membership-bypass` | 1,645,524 | 字符串表中出现 `qsvip` 切片 |

这两处不能单独证明“绕过成功”，但足以构成实质阻断风险；在没有未混淆上游与授权说明前，不得按安全通过处理。

### 5.3 网络与域名

- 静态提取到 9 个 URL 字面量匹配，其中 8 个为字符串表切片；
- `hosts.txt` 里的 `ap`、`api`、`mu`、`mus`、`oi`、`pr`、`175` 等是片段，**不是完整域名**，不能加入白名单；
- `github.com` 来自脚本头声明的 `@repository`，但该 URL 当前返回 404；
- 主机清单不可信（`host_inventory_reliable=false`），域名独立审查未完成。

### 5.4 文件完整性

- 括号/引号配对检查提示“疑似截断”，偏移 1,822,743；
- 这是疑似信号，仅把结论压回 `NEEDS_REVIEW` 方向；本文件已因上述 BLOCK 规则判 `BLOCKED`；
- 超大外部依赖记录 0，嵌入式 Base64 资源记录 0。

## 6. 准入处理

K6.3 只做证据驱动的静态状态更新，不授予任何运行或默认资格：

```text
STATIC_NEEDS_REVIEW
  → STATIC_BLOCKED        （新增完整扫描证据）
  → RUNTIME_COMPATIBLE    （禁止，尚未进入运行时）
  → DEFAULT_ELIGIBLE      （禁止）
```

`CommunityAdmissionLedger` 中 V6 的记录已更新为：

- 状态：`STATIC_BLOCKED`
- 证据：`SOURCE_BYTES`、`LEDGER_SHA_MATCH`、`STATIC_SCAN_RUN`
- 原因：完整扫描覆盖 100%，59,199 处 `_0x` 混淆、2 处会员绕过、8 个未审域名片段；无上游来源与 LICENSE。

## 7. 自动化测试

| 测试 | 覆盖 |
|---|---|
| `installationPolicyLimitIsUnchangedWhileCompleteAuditReadsTheWholeFile` | 正式 1MB 上限不变；完整审计发现尾部恶意样本 |
| `chunkBoundaryPatternIsDetectedExactlyOnce` | 分块边界命中只记录一次 |
| `crossChunkCredentialIsDetectedAndRedacted` | 跨块凭据命中且脱敏 |
| `truncatedFileIsFlaggedAsNeedsReviewNotClean` | 截断识别 |
| `wholeFileCoverageAndSha256AreReported` | 覆盖率与 SHA 一致 |
| `sha256MismatchKeepsTheFileInNeedsReview` | SHA 不一致保持待审 |
| `hostsExtractedFromTheScriptAreNeverTreatedAsReviewed` | 脚本不能自授权域名 |
| `oversizedDependenciesAndEmbeddedResourcesAreRecordedSeparately` | 超大依赖与嵌入资源分账 |
| `missingBytesNeverBecomeCleanOrDefaultEligible` | 缺证据不得 CLEAN/默认启用 |
| `K63CompleteAuditHarness.v6IsScannedAcrossTheWholeFileWithoutExecutingIt` | 本地真实 V6 字节的 SHA、覆盖率、状态门禁 |

## 8. 安全边界声明

- 未执行 V6；
- 未放宽全局脚本体积策略；
- 未把片段域名加入白名单；
- 未关闭 SSRF、Gateway、域名审查；
- 未自动批准候选；
- 未扩大 `defaultExecutableIds()`。

## 9. 后续路线

K6.4 若继续 V6，只能走以下两条路：

1. 找到可核对 SHA、未混淆、无会员/付费绕过的原作者版本；
2. 放弃该字节，另写独立、可审计、授权明确的 Provider。

不得在这份 1.82MB 混淆字节上做“删掉两处 SVIP 字符串就算合规”的处理。
