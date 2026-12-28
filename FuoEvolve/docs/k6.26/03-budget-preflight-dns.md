# K6.26 文档 03：统一预算、流预检与 DNS 安全（包 C）

代码提交：`60b16fe`（`fix(aggregate): unify backend budget accounting and harden preflight DNS`）。

## 1. 单线 deadline 与预算分配（`provider/runtime/.../AggregateScheduler.kt`）

- `InFlightEntry` 携带 `deadlineMs`（leader 启动 `lineDeadlineMs = min(started + spec.timeout, requestDeadline)`，`:519`）；executor 与预检共用该单线 deadline，不再各自另起满额超时。
- `runBackendOnce`（`:614`）：`executorBudgetMs = (remainingForLine - preflightWindowMs).coerceAtLeast(MIN_EXECUTOR_BUDGET_MS)`（`:631`）传给 `withTimeoutOrNull(executorBudgetMs)`；执行后按剩余预算给预检 `preflightBudgetMs`，剩余不足则 `Failure(Timeout, "预检剩余预算不足")`；预检实现 `KtorStreamPreflightProbe.probe(url, headers, expectedDurationMs, timeoutMs)` 取 `min(timeoutMillis, timeoutMs)` 且逐跳重定向共享同一绝对 deadline，绝不每跳重置满额超时。
- follower 等待上限 `waitBudgetMs = inFlightEntry.deadlineMs - nowMillis() + FOLLOWER_WAIT_GRACE_MS`（`:567`），`<=0` 不等。
- 预检失败按 `StreamPreflightFailureKind` 映射（`:692`）：`PreviewBitrate` → `AggregateFailureKind.PreviewOnly`，`Timeout` → `Timeout` 等；`PreviewOnly` 在 `updateHealth`（`:738`）不增加 `consecutiveFailures`、不设置 `cooldownUntil`（不冷却整个后端，只记 attempt 失败）。
- `StreamPreflight.kt`：`MIN_ESTIMATED_BPS = 64_000.0`（`:368`），期望时长 ≥`MIN_BITRATE_CHECK_DURATION_MS(60_000L)` 且估算码率低于 64kbps 判疑似试听（240s 歌曲 30s@320k 试听约 40kbps 拦；128k 完整曲约 100~135kbps 不误杀，短歌 <60s 不误杀）。
- `AggregateBackendOutcome.Success` 新增 `preflightTotalBytes: Long?`（`AggregateModels.kt`），`runBackendOnce` 成功时写入 `check.contentRangeTotalBytes`；`assessQuality`（`:799-801`）优先用 `preflightTotalBytes` 计 `inferredKbps`，为 null 且非 `lengthUnverified` 才回退 `declaredSizeBytes`，纠正后端 JSON 虚报 size。

## 2. DNS 与 SSRF 收敛（`provider/runtime/.../AggregateUrlPolicy.kt`）

- 可变 `dnsResolver` 收敛为不可变 `AggregateDnsPolicy` 原子快照，`dnsResolverInstalled` 默认 `false`（纯单测离线不做真实 DNS）；仅能通过 `installDnsResolver(resolver, timeoutMs)` 安装、`currentDnsPolicy()` / `restoreDnsPolicy(policy)` 读写快照（`:74-96`）。
- 已安装解析器超时、异常或返回空列表均按 fail-closed 拒绝（`:186`），杜绝「以为开了 DNS 检查其实永远放行」。
- `isUnsafeIpv6`（`:328`）完整解析 8 组（点分十进制尾转两 16-bit 组），覆盖 IPv4-mapped（`::ffff:7f00:1`、`0:0:0:0:0:ffff:7f00:1`、`::ffff:a00:1`、`::ffff:0a00:1`、`::ffff:ac10:1`、`::ffff:c0a8:1`）与 IPv4-compatible（`::127.0.0.1`）私网，非法 IPv6 一律 fail-closed 拒绝。
- 三处生产组合根显式安装真实 DNS：
  - Android：`androidApp/src/main/kotlin/org/feeluown/mobile/AndroidDnsInjection.kt`（`install()`）；
  - Desktop：`shared/src/desktopMain/kotlin/org/feeluown/mobile/DesktopAppHost.kt`（`InetAddress.getAllByName` + Dispatchers.IO + 1.5s）；
  - JVM 全链路 Runner：`shared/src/desktopTest/kotlin/org/feeluown/mobile/K626ColdStartPlaybackJvmRunner.kt`（`installDnsResolver` + `dnsResolverInstalled=true` 写入证据 JSON）；生产调度器对照 runner `K625ProductionSchedulerJvmRunner.kt` 同样安装。
- 日志脱敏与跨域剥 Cookie/Authorization 保持；`redactStripsQueryTokensAndSignatures` 等回归测试通过。

## 3. 包 C 测试

- `AggregateSchedulerTest`：新增 `K6_26 executor4s加预检1_2s在6s总预算下不被提前取消且成为胜者`（虚拟时钟 4s executor + 1.2s 预检 = 5.2s，不被旧 5.25s 固定等待误杀）、follower 对齐、预检总长纠偏质量校验、PreviewOnly 不冷却，共 13 套件 85 用例 0 失败。
- `StreamPreflightProbeTest`：64kbps 边界、多跳共享预算、失败分类。
- `AggregateUrlPolicySecurityTest` / `K625AndroidSafetyTest`：IPv6 映射各形式、DNS 空结果 fail-closed、策略快照与组合根安装。
