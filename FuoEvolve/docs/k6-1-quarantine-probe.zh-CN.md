# K6.1 / K6.1.1 社区音源隔离兼容性探测器（Quarantine Probe）实现与验证

> K6.1 日期：2026-12-11　基线：`79df161`
> K6.1.1 日期：2026-12-12　基线：`9d45562`
> 分支：`work/android-community-discovery`
> 性质：**实现 + 验证报告**。只回答「脚本能不能在本项目的 LX 运行时里跑起来」，不做音源可用性审计，
> 不评估版权合规，不给出「能不能用」的结论。
> 边界：探测期间**不建立任何真实互联网连接**，全部请求由 `MockEngine` 接管。

## 0. 结论先行

**探测器已落地为可运行的 Kotlin 代码，并跑出了可复核的逐项结果。**

- 探测相关的 5 个文件**全部位于 test source set**，生产 target 的 jar / klib / aar 里不含任何探测类型。
- 35 个探测器行为用例 + 1 个 13 候选清单用例，全部通过。
- 13 个候选里**只有 1 个**（`yuningxi`）本地有真实字节并跑通：加载 → 初始化 → 声明 `kg/kw/mg/tx/wy` 五个平台 →
  `RUNTIME_COMPATIBLE`，SHA 与台账登记值逐字一致。**其余 12 个本地没有脚本字节，如实标记
  `SOURCE_BYTES_NOT_AVAILABLE` + `static=NOT_RUN`（静态扫描从未执行），不下载、不编造、不给运行结论。**

一句话概括能力边界：**它证明的是「能跑」，不是「能用」。** `RUNTIME_COMPATIBLE` 只代表脚本在隔离沙箱里
成功注册了 `request` 处理器，与真实平台返回什么、能不能播、有没有版权，全部无关。

## 1. 交付物一：代码结构

| 文件 | 位置 | 职责 |
| --- | --- | --- |
| `QuarantineProbeModels.kt` | `provider/lxruntime/src/commonTest/…/provider/lx/` | 结果模型，纯数据；**仅测试代码** |
| `ProbeErrorSummary.kt` | 同上 | 集中式异常脱敏 + 截断 |
| `QuarantineProbeRunner.kt` | 同上 | 探测流程编排，`internal class`，仅测试可见 |
| `QuarantineProbeTest.kt` | 同上 | 35 个行为用例 |
| `QuarantineProbeCandidateReportTest.kt` | `provider/lxruntime/src/androidHostTest/…/provider/lx/` | 13 候选清单探测 + 写出可复核报告 |

K6.1.1 删除：`provider/sourceupdate/src/commonMain/…/sourceupdate/CommunityProbeModels.kt`。

### 1.1 Source Set 审查（K6.1.1 修复项 D）

K6.1 初版把结果模型放在 `provider:sourceupdate` 的 `commonMain`，理由是「报告生成要复用」。
这个理由不成立：`androidHostTest` 在默认层级下本来就依赖 `commonTest`，不存在反向依赖问题。
K6.1.1 已将其移入 `provider/lxruntime/src/commonTest`，并把文件更名为 `QuarantineProbeModels.kt`
以匹配它所属的模块。

审查证据：

| 证据 | 方法 | 结果 |
| --- | --- | --- |
| 生产代码零引用 | 全仓 grep `ProbeRuntimeResult\|ProbeSourceIdentity\|ProbeVerdict\|ProbeLoadStatus\|ProbeInitializeStatus\|ProbeNetworkResult` | 除模型文件自身外，命中全部在 test source set |
| 生产产物不含模型 | `unzip -l provider/sourceupdate/build/libs/sourceupdate-desktop.jar \| grep -i probe` | 无输出 |
| 生产产物不含模型 | `unzip -l provider/lxruntime/build/libs/lxruntime-desktop.jar \| grep -i probe` | 无输出 |
| 测试产物含模型 | `ls provider/lxruntime/build/classes/kotlin/desktop/test/…/lx/ \| grep Probe` | `ProbeErrorSummary` / `ProbeRuntimeResult` / `ProbeStaticStatus` 等齐全 |
| iOS 测试 klib 含模型 | 检索 `iosArm64/test/klib` 的 `strings.knt` 与 `linkdata` | 命中 `ProbeRuntimeResult` |

结论：**不需要保留任何生产 API**。模型、流程、脱敏全部只存在于测试源集，Android / Desktop / iOS 的
正式产物都不包含它们。

### 1.2 结论分档，不压成一个布尔

`ProbeVerdict`（`QuarantineProbeModels.kt:87`）：

| 取值 | 含义 |
| --- | --- |
| `STATIC_BLOCKED` | 静态扫描命中「不能执行」规则（混淆、会员绕过等），未进运行时 |
| `LOAD_FAILED` | 超体积 / SHA 失配 / `load()` 抛错，未进初始化 |
| `INITIALIZE_FAILED` | 加载成功但 `initialize()` 失败（无 `inited`、`inited` 报失败、缺必需 Host API） |
| `RUNTIME_COMPATIBLE` | 加载 + 初始化成功，且声明了 `request` 处理器 |
| `PARTIAL` | 加载 + 初始化成功，但没有 `request` 处理器 |
| `NOT_RUN` | 没跑（含字节缺失） |

静态扫描另有独立状态 `ProbeStaticStatus`（`:39`）：`NOT_RUN` / `CLEAN` / `NEEDS_REVIEW` / `BLOCKED`，
并提供 `staticScanPerformed`（`:113`）把「有没有查过」显式暴露给报告。

## 2. 交付物二：探测流程

`QuarantineProbeRunner.probe()`（`QuarantineProbeRunner.kt:58`）按固定顺序执行，任一步失败即返回，
后续步骤不再执行：

| # | 步骤 | 失败时 `loadStatus` | 关键实现 |
| --- | --- | --- | --- |
| 1 | 计算字节数、SHA256、读取 `@version` | — | `:64-73` |
| 2 | 静态扫描（空白名单） | — | `:76` `SourceStaticPolicy.scan(sourceText, emptySet())` |
| 3 | 体积门禁 `> LxProtocol.MAX_SCRIPT_BYTES` | `OVERSIZED` | `:80-90`，不执行 |
| 4 | SHA 与台账比对 | `SHA_MISMATCH` | `:91-101`，台账未登记则视为「无法核对」而非失配 |
| 5 | 检查「不能执行」的静态问题 | `STATIC_BLOCKED` | `:104-115` |
| 6 | `runtime.load(allowedHosts = emptySet())` | `LOAD_FAILED` | `:121-136` |
| 7 | `runtime.initialize()` | `LOADED` + `INITIALIZE_FAILED` | `:138-153` |
| 8 | `hasRequestHandler()` → `RUNTIME_COMPATIBLE` / `PARTIAL` | — | `:154-162` |
| 9 | `finally` 中 `withContext(NonCancellable) { runtime.close() }` | — | `:176-190` |

### 2.1 `undeclared-host` 为什么不算阻断

静态扫描用**空白名单**，所以脚本里出现的任何域名都必然被判 `undeclared-host`。如果把它当作阻断条件，
任何真实脚本都跑不起来——这不是脚本的问题，是探测阶段还没有「声明」这个概念。

`intrinsicBlockReasonsOf()`（`QuarantineProbeModels.kt:130`）因此显式排除这条规则：

```kotlin
internal fun intrinsicBlockReasonsOf(findings: List<StaticFinding>): List<String> =
    findings
        .filter { it.severity == StaticSeverity.BLOCK && it.ruleId != ProbeRuntimeResult.UNDECLARED_HOST_RULE }
        .map { "${it.ruleId}: ${it.message}" }
```

这条区分**只影响是否继续做兼容性探测，不改变 `staticStatus` 的原始结论**——扫描报告仍然如实标 `BLOCKED`，
用例 `an undeclared host is recorded but does not stop the probe` 把这两件事同时断言死了。

### 2.2 错误摘要：先脱敏，再截断（K6.1.1 修复项 B）

K6.1 初版只做 `take(240)`。截断只限制长度，不改变内容：异常消息里如果带 `Cookie: MUSIC_U=…`、
`Authorization: Bearer …`、`cardKey=…` 或 `?token=…`，截断后照样会把值原样写进报告。

`ProbeErrorSummary`（`ProbeErrorSummary.kt:15`）按固定顺序做五类替换，再限长 240：

| 顺序 | 规则 | 覆盖内容 | 实现 |
| --- | --- | --- | --- |
| 1 | `USERINFO` | `scheme://user:pass@host` 的用户信息 | `:23` |
| 2 | `QUERY` | URL 查询串中的 `token` / `key` / `sign` / `auth` / `cookie` / `cardkey` / `musickey` / `music_u` / `music_a` | `:26-29` |
| 3 | `HEADER` | `Cookie:` / `Set-Cookie:` / `Authorization:` 整行取值 | `:32-34` |
| 4 | `KEY_VALUE` | `token` / `cardKey` / `music_u` / `secret` / `appkey` / `password` 等 `name=value` | `:37-39` |
| 5 | `CHINESE_KEY` | `卡密` / `共享密钥` / `密钥` 后跟的值 | `:42` |

顺序有讲究：先抹有明确边界的 URL 部分，再抹头部整行，最后抹通用键值对。反过来做的话，
`Cookie:` 规则会把后面的 URL 一起吃掉。

保留异常类型名（`:53-55`），因此网络拒绝、初始化失败、超时仍可区分；不展开 cause 链——cause 里的
消息同样可能带凭据；不做「整条丢弃」，避免把所有错误伪装成同一个错误。

### 2.3 协程取消传播（K6.1.1 修复项 C）

K6.1 初版用宽泛的 `catch (Exception)` 处理 load / initialize，`CancellationException` 会被吞成
`LOAD_FAILED` / `INITIALIZE_FAILED`；`hasRequestHandler` 还包在 `runCatching` 里，同样吞取消。

现在的处理：

- load（`:123-125`）、initialize（`:140-141`）、`hasRequestHandler`（`:156-157`）、`close`（`:182-184`）
  四处都是 `catch (cancelled: CancellationException) { throw cancelled }` **先行重抛**；
- 普通异常仍按原状态模型转换，分类不变；
- `finally` 用 `withContext(NonCancellable)` 包住 `close()`（`:179`），保证取消传播时 QuickJS context
  仍被释放，而不是被取消检查直接打断；
- 关闭阶段的普通异常有意吞掉（`:185-188`）：清理失败不能覆盖探测结果。

顺带修掉一个真实缺陷：K6.1 初版的 `finally` 只包住 `initialize()` 之后，**`load()` 抛异常时 runtime 根本没关**。
现在 `try` 从 `runtimeFactory()` 之后立即开始（`:117-120`），load 失败、初始化失败、取消三条路径都走同一个
`finally`。

## 3. 交付物三：13 个候选的真实探测结果

来源：`provider/lxruntime/build/k6-1-quarantine-probe.txt`（由 `QuarantineProbeCandidateReportTest` 生成，
每行一个候选，字段固定便于 grep）。

| 候选 | 台账 ID | 台账状态 | 本地字节 | 静态扫描 | 结论 |
| --- | --- | --- | --- | --- | --- |
| 长青 | `changqing` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 星澜 | `stellarwave` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 元力菌 | `yuanli-decompiled` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 念心 | `nianxin` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 全豆要 | `qdy` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| **LX-玉宁熙** | `yuningxi` | QUARANTINED | **144,621 B** | `CLEAN`（已执行） | **`RUNTIME_COMPATIBLE`** |
| 墨澜音乐源 | `molan` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 星海音乐源 | `xinghai` | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 溯音 | `suyin` | LX_RUNTIME_LOAD_PASSED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 音乐下载器 V6 | `music-downloader-v6`（K6.2 补登记） | BLOCKED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 忆音 | `yiyin` | UNVERIFIABLE | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| 统一音乐源 | `tongyi` | UNVERIFIABLE | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |
| Fish-Music | `fish-music` | OBFUSCATED | 无 | `NOT_RUN` | `SOURCE_BYTES_NOT_AVAILABLE` |

五种状态必须分开看，不能互相替代：

| 状态 | 12 个缺字节候选 | 玉宁熙 |
| --- | --- | --- |
| 静态扫描是否执行 | **未执行**（`static_scan_performed=false`） | 已执行（`true`） |
| Runtime 是否加载 | 未加载 | 已加载 |
| 初始化是否执行 | 未执行 | 已执行 |
| 是否有运行结论 | 无（`NOT_RUN`） | `RUNTIME_COMPATIBLE` |

### 3.1 玉宁熙的完整结果（唯一有真实字节的候选）

```
candidate=yuningxi requested=LX-玉宁熙 registry=lx-玉宁熙-Pro audit=QUARANTINED
  bytes=144621
  sha_expected=5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79
  sha_actual  =5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79
  load=LOADED init=INITIALIZED verdict=RUNTIME_COMPATIBLE
  platforms=kg/kw/mg/tx/wy static=CLEAN static_scan_performed=true
  intrinsic_blocks=0 elapsed_ms=2254
```

三点必须说明清楚：

1. **SHA 逐字一致**，说明本地这份字节就是台账登记的那一份，没有版本漂移。
2. `platforms=kg/kw/mg/tx/wy` 是脚本自己在 `inited` 事件里声明的，不是产品认可的可用平台列表。
3. `elapsed_ms=2254` 主要是 QuickJS context 首次创建 + 脚本求值的耗时，不是网络耗时（全程无真实网络）。

### 3.2 为什么 12 个候选没有字节

本地 `src/androidHostTest/resources/third-party/` 里只有 15 个脚本，与用户点名的 13 个交集只有 `yuningxi.js`。
其余 12 个**从未下载到本地**。探测器对这种情况的处理是 `bytesNotAvailable()`（`:199-217`），
显式返回 `fileSize = 0`、`actualSha256 = ""`、`staticStatus = NOT_RUN`、`verdict = NOT_RUN`——不下载、不占位、不编造。

> 后续：K6.2 已补登记 `music-downloader-v6`，并从可验证合集仓库取得字节（1,822,744B）。
> 该文件超过 `SourceStaticPolicy` 默认 1MB 上限，静态判 `oversized` BLOCKED；详见
> [k6-2-candidate-audit.zh-CN.md](k6-2-candidate-audit.zh-CN.md)。

## 4. K6.1.1 修复记录（修复前后对照）

| 缺陷 | 修复前行为 | 修复后行为 | 关键代码 |
| --- | --- | --- | --- |
| A. 未扫描标成 CLEAN | `bytesNotAvailable()` 返回 `staticVerdict = CLEAN` | 新增 `ProbeStaticStatus.NOT_RUN`；缺字节返回 `NOT_RUN` + `staticScanPerformed = false` | `QuarantineProbeModels.kt:39`、`QuarantineProbeRunner.kt:212` |
| B. 异常只截断不脱敏 | `describe()` 仅 `take(240)` | `ProbeErrorSummary` 五类正则脱敏后再截断 | `ProbeErrorSummary.kt:15-73` |
| C. 取消被吞 | `catch (Exception)` 把取消记成 `LOAD_FAILED` / `INITIALIZE_FAILED`；`runCatching` 吞取消 | 四处 `CancellationException` 先行重抛；`finally` 用 `NonCancellable` 保证关闭 | `QuarantineProbeRunner.kt:123,140,156,179` |
| C'. load 失败漏关 runtime | `finally` 只包住 initialize 之后 | `try` 从 runtime 创建后开始，三条路径都走同一 `finally` | `QuarantineProbeRunner.kt:117-120` |
| D. 模型进生产产物 | `CommunityProbeModels.kt` 在 `sourceupdate/commonMain` | 移至 `lxruntime/commonTest`，生产 jar 零 Probe 类 | 见 §1.1 证据表 |

## 5. 验证记录

### 5.1 测试用例

实际执行命令（三套件一次性执行）：

```bash
./gradlew :provider:lxruntime:desktopTest :provider:lxruntime:testAndroidHostTest \
          :provider:sourceupdate:desktopTest --no-daemon --no-parallel
```

| 套件 | 类 | 用例 | 失败 | 错误 |
| --- | --- | --- | --- | --- |
| `:provider:lxruntime:desktopTest` | 14 | 136 | 0 | 0 |
| `:provider:lxruntime:testAndroidHostTest` | 12 | 124 | 0 | 0 |
| `:provider:sourceupdate:desktopTest` | 23 | 157 | 0 | 0 |

`QuarantineProbeTest` 共 35 个用例（K6.1 原有 19 个全部保留 + K6.1.1 新增 16 个），分五组：

| 组 | 用例 |
| --- | --- |
| 兼容性 | 健康脚本 `RUNTIME_COMPATIBLE`、无 `inited` 判初始化失败、无 `request` 处理器判 `PARTIAL`、`inited` 报失败 |
| 字节门禁 | SHA 失配、超体积、混淆静态阻断、会员绕过静态阻断、未声明域名不阻断 |
| 能力探测 | 社区 `search` 可派发并解析、标准 `musicUrl` 走产品 API 解析 |
| 隔离与生命周期 | 空白名单不发请求、已声明域名被 MockEngine 拦截、异步响应不可见（已知限制）、两个候选不共享全局、初始化失败仍关闭、新版本不复用旧 SHA、缺失字节不伪造 |
| **K6.1.1 新增** | 见 §5.2 |

### 5.2 K6.1.1 新增的 16 个用例

| 覆盖点 | 用例名 |
| --- | --- |
| A. 缺字节 → 未扫描 | `a candidate without bytes reports static scan as not run` |
| A. 有字节 → 已扫描 | `a candidate with bytes reports static scan as performed` |
| A. 两态不可混淆 | `not run and clean are never conflated` |
| B. Cookie 头脱敏 | `a cookie header in the error message is redacted` |
| B. Authorization 脱敏 | `an authorization header in the error message is redacted` |
| B. 卡密脱敏 | `a card key in the error message is redacted` |
| B. URL 查询参数脱敏 | `a token query parameter in the error message is redacted` |
| B. URL 用户信息脱敏 | `url userinfo is redacted` |
| B. 长脚本片段不整段输出 | `a long script fragment is truncated instead of echoed` |
| B. 错误类别仍可区分 | `the summary keeps the error category distinguishable` |
| B. 秘密真实进入异常路径 | `a script that throws a cookie never leaks it into the probe result` |
| C. load 阶段取消传播 | `cancellation during load propagates and still closes the runtime` |
| C. initialize 阶段取消传播 | `cancellation during initialize propagates and still closes the runtime` |
| C. 真实 job 取消也清理 | `a real job cancellation still closes the runtime` |
| C. 普通 load 失败仍分类 | `a plain load failure is still reported as a load failure` |
| C. 普通初始化失败仍分类 | `a plain initialize failure is still reported as an initialize failure` |

关键验证方式：脱敏类用例**让秘密值真正进入异常消息**（例如脚本 `throw new Error("Cookie: MUSIC_U=SECRET_COOKIE_123")`），
再断言 `runtimeError` 中不含该秘密且含 `[REDACTED]`——而不是把秘密放在脚本变量里就宣称「不会泄露」。

### 5.3 编译目标

| 目标 | 结果 |
| --- | --- |
| `:provider:lxruntime:compileAndroidMain` | 通过 |
| `:provider:sourceupdate:compileAndroidMain` | 通过 |
| `:provider:lxruntime:compileKotlinIosArm64` | 通过 |
| `:provider:lxruntime:compileKotlinIosSimulatorArm64` | 通过 |
| `:provider:lxruntime:compileTestKotlinIosArm64` | 通过 |
| `:provider:lxruntime:compileTestKotlinIosSimulatorArm64` | 通过 |

iOS 目标在 Windows 上可以完成 **klib 编译**（Kotlin/Native 支持交叉编译），只有最终链接成 framework 需要 macOS。
因此本轮能验证「iOS 源码可编译」，**不能验证「iOS 可运行」，也没有完成 framework link**。

### 5.4 顺带修掉的既有缺陷（K6.1）

`LxTimerTest.kt` 位于 `commonTest`，却用了 JVM 专有的 `synchronized`（原 `:52`、`:54`），
导致 `compileTestKotlinIosSimulatorArm64` 直接编译失败——这是仓库既有问题，与 K6.1 无关，但不修就无法完成
「iOS 测试源码编译」这一验收项。

改法是最小替换：`synchronized(lock)` → `kotlin.concurrent.atomics.AtomicInt`（Kotlin 2.4.10 提供），
语义等价（计数递增与读取都是原子的），且跨平台可用。改动仅限 `CountedClient` 这一个私有类，未触碰任何测试断言。

## 6. 已知限制（必须如实记录）

1. **异步响应拿不到返回值。** `dispatchForAudit` 的模块虽然用了 top-level await，但 QuickJS 的 `evaluate`
   在宿主网络回调完成前就返回，读到的结果仍是 `null`。因此「派发成功」只能证明请求被**发起**，不能证明拿到响应。
   同步 Promise 的处理器不受影响。已固化为用例 `audit dispatch does not surface an asynchronous response`，
   避免后续误读为「探测失败」。
2. **12 个候选未实际探测。** 没有字节就没有结论，本报告不对它们的兼容性做任何推测；
   它们的静态扫描状态是 `NOT_RUN`（未执行），不是 `CLEAN`。
3. **`RUNTIME_COMPATIBLE` 不等于可播放。** 它只覆盖「加载 + 初始化 + 注册处理器」，
   不覆盖真实搜索、真实解析、真实播放。按既有分级属于 `LX_RUNTIME_LOAD` / `SIMULATED_INIT` 级，**不是** `REAL_*` 级。
4. **探测不改台账。** 用例断言探测前后 `CommunitySourceRegistry` 的全部状态逐项一致，
   且没有任何候选被推进到 `ELIGIBLE_FOR_CONTROLLED_TEST`。隔离结论原样保留。
5. **脱敏是正则黑名单，不是数据流污点分析。** 它覆盖报告列出的五类形态；未列出的自定义字段名
   （例如 `my_custom_secret=`）不会被识别。这一层是「降低泄露面」，不能当成「保证不泄露」的证明。

## 7. 复现方式

```bash
# 13 候选清单探测（产出 build/k6-1-quarantine-probe.txt）
./gradlew :provider:lxruntime:testAndroidHostTest \
  --tests "org.feeluown.mobile.provider.lx.QuarantineProbeCandidateReportTest"

# 探测器行为用例
./gradlew :provider:lxruntime:desktopTest \
  --tests "org.feeluown.mobile.provider.lx.QuarantineProbeTest"
```

在内存紧张的机器上，测试 JVM 可能因系统提交内存耗尽而崩在 `G1 virtual space` 上（不是用例失败）。
本轮验证时用了一个**不进仓库**的临时 init 脚本，把测试 JVM 切到 Serial GC 并压到 256m：

```groovy
gradle.allprojects { p ->
    p.tasks.withType(Test).configureEach { t ->
        minHeapSize = '32m'; maxHeapSize = '256m'
        jvmArgs '-XX:+UseSerialGC', '-XX:TieredStopAtLevel=1',
                '-XX:ReservedCodeCacheSize=48m', '-XX:MaxMetaspaceSize=192m', '-Xss512k'
    }
}
```

这只是本机跑测试的临时手段，**没有提交进仓库**，不改变项目的正式构建配置。
