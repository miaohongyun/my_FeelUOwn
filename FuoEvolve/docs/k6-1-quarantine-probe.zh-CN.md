# K6.1 社区音源隔离兼容性探测器（Quarantine Probe）实现与验证

> 日期：2026-12-11　基线：`79df161`　分支：`work/android-community-discovery`
> 性质：**实现 + 验证报告**。只回答「脚本能不能在本项目的 LX 运行时里跑起来」，不做音源可用性审计，
> 不评估版权合规，不给出「能不能用」的结论。
> 边界：探测期间**不建立任何真实互联网连接**，全部请求由 `MockEngine` 接管。

## 0. 结论先行

**探测器已落地为可运行的 Kotlin 代码，并跑出了可复核的逐项结果。**

- 新增 3 个文件：1 个生产侧纯数据模型 + 2 个测试侧类；探测逻辑只存在于 test source set，不进入生产产物。
- 19 个探测器行为用例 + 1 个 13 候选清单用例，全部通过。
- 13 个候选里**只有 1 个**（`yuningxi`）本地有真实字节并跑通：加载 → 初始化 → 声明 `kg/kw/mg/tx/wy` 五个平台 →
  `RUNTIME_COMPATIBLE`，SHA 与台账登记值逐字一致。**其余 12 个本地没有脚本字节，如实标记
  `SOURCE_BYTES_NOT_AVAILABLE`，不下载、不编造、不给运行结论。**

一句话概括能力边界：**它证明的是「能跑」，不是「能用」。** `RUNTIME_COMPATIBLE` 只代表脚本在隔离沙箱里
成功注册了 `request` 处理器，与真实平台返回什么、能不能播、有没有版权，全部无关。

## 1. 交付物一：代码结构

| 文件 | 位置 | 职责 |
| --- | --- | --- |
| `CommunityProbeModels.kt` | `provider/sourceupdate/src/commonMain/…/sourceupdate/` | 结果模型，纯数据，无逻辑依赖 |
| `QuarantineProbeRunner.kt` | `provider/lxruntime/src/commonTest/…/provider/lx/` | 探测流程编排，`internal class`，仅测试可见 |
| `QuarantineProbeTest.kt` | 同上 | 19 个行为用例 |
| `QuarantineProbeCandidateReportTest.kt` | `provider/lxruntime/src/androidHostTest/…/provider/lx/` | 13 候选清单探测 + 写出可复核报告 |

### 1.1 为什么结果模型放在生产 source set

`CommunityProbeModels.kt` 放在 `commonMain` 而不是 test set，原因只有一个：`ProbeRuntimeResult`
需要被报告生成与后续工具复用，放 test set 会导致 androidHostTest 反向依赖 commonTest 的内部类型。
它是**纯数据类 + 枚举，没有任何探测逻辑**——真正的执行逻辑仍然只在 `QuarantineProbeRunner`（test set）里。

### 1.2 四种结论分开表达，不压成一个布尔

`ProbeVerdict`（`CommunityProbeModels.kt:52`）：

| 取值 | 含义 |
| --- | --- |
| `STATIC_BLOCKED` | 静态扫描命中「不能执行」规则（混淆、会员绕过等），未进运行时 |
| `LOAD_FAILED` | 超体积 / SHA 失配 / `load()` 抛错，未进初始化 |
| `INITIALIZE_FAILED` | 加载成功但 `initialize()` 失败（无 `inited`、`inited` 报失败、缺必需 Host API） |
| `RUNTIME_COMPATIBLE` | 加载 + 初始化成功，且声明了 `request` 处理器 |
| `PARTIAL` | 加载 + 初始化成功，但没有 `request` 处理器 |
| `NOT_RUN` | 没跑（含字节缺失） |

用布尔会把「跑不起来」和「跑起来了但没声明能力」混成同一个答案，这是刻意避免的。

## 2. 交付物二：探测流程

`QuarantineProbeRunner.probe()`（`QuarantineProbeRunner.kt:34`）按固定顺序执行，任一步失败即返回，
后续步骤不再执行：

| # | 步骤 | 失败时 `loadStatus` | 关键实现 |
| --- | --- | --- | --- |
| 1 | 计算字节数、SHA256、读取 `@version` | — | `:41-49` |
| 2 | 静态扫描（空白名单） | — | `:52` `SourceStaticPolicy.scan(sourceText, emptySet())` |
| 3 | 体积门禁 `> LxProtocol.MAX_SCRIPT_BYTES` | `OVERSIZED` | `:54-63`，不执行 |
| 4 | SHA 与台账比对 | `SHA_MISMATCH` | `:64-73`，台账未登记则视为「无法核对」而非失配 |
| 5 | 检查「不能执行」的静态问题 | `STATIC_BLOCKED` | `:76-92` |
| 6 | `runtime.load(allowedHosts = emptySet())` | `LOAD_FAILED` | `:94-111` |
| 7 | `runtime.initialize()` | `LOADED` + `INITIALIZE_FAILED` | `:115-127` |
| 8 | `hasRequestHandler()` → `RUNTIME_COMPATIBLE` / `PARTIAL` | — | `:128-141` |
| 9 | `finally` 中 `runtime.close()` | — | `:142-144` |

### 2.1 `undeclared-host` 为什么不算阻断

静态扫描用**空白名单**，所以脚本里出现的任何域名都必然被判 `undeclared-host`。如果把它当作阻断条件，
任何真实脚本都跑不起来——这不是脚本的问题，是探测阶段还没有「声明」这个概念。

`ProbeRuntimeResult.intrinsicBlockReasons`（`CommunityProbeModels.kt:83`）因此显式排除这条规则：

```kotlin
val intrinsicBlockReasons: List<String>
    get() = staticFindings
        .filter { it.severity == StaticSeverity.BLOCK && it.ruleId != UNDECLARED_HOST_RULE }
        .map { "${it.ruleId}: ${it.message}" }
```

这条区分**只影响是否继续做兼容性探测，不改变 `staticVerdict` 的原始结论**——扫描报告仍然如实标 `BLOCKED`，
用例 `an undeclared host is recorded but does not stop the probe` 把这两件事同时断言死了。

### 2.2 错误信息截断

第三方脚本的异常 message 里可能带 URL、token、甚至整段脚本内容。`describe()`（`:192`）统一截断到 240 字符，
用例 `script content never leaks into the error text` 用一个带 `MUSIC_U=SECRET_TOKEN_ABC` 的夹具验证凭据不会外泄。

## 3. 交付物三：13 个候选的真实探测结果

来源：`provider/lxruntime/build/k6-1-quarantine-probe.txt`（由 `QuarantineProbeCandidateReportTest` 生成，
每行一个候选，字段固定便于 grep）。

| 候选 | 台账 ID | 台账状态 | 本地字节 | 结论 |
| --- | --- | --- | --- | --- |
| 长青 | `changqing` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 星澜 | `stellarwave` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 元力菌 | `yuanli-decompiled` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 念心 | `nianxin` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 全豆要 | `qdy` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| **LX-玉宁熙** | `yuningxi` | QUARANTINED | **144,621 B** | **`RUNTIME_COMPATIBLE`** |
| 墨澜音乐源 | `molan` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 星海音乐源 | `xinghai` | BLOCKED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 溯音 | `suyin` | LX_RUNTIME_LOAD_PASSED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 音乐下载器 V6 | 未登记 | — | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 忆音 | `yiyin` | UNVERIFIABLE | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| 统一音乐源 | `tongyi` | UNVERIFIABLE | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |
| Fish-Music | `fish-music` | OBFUSCATED | 无 | `SOURCE_BYTES_NOT_AVAILABLE` |

### 3.1 玉宁熙的完整结果（唯一有真实字节的候选）

```
candidate=yuningxi requested=LX-玉宁熙 registry=lx-玉宁熙-Pro audit=QUARANTINED
  bytes=144621
  sha_expected=5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79
  sha_actual  =5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79
  load=LOADED init=INITIALIZED verdict=RUNTIME_COMPATIBLE
  platforms=kg/kw/mg/tx/wy static=CLEAN intrinsic_blocks=0 elapsed_ms=2530
```

三点必须说明清楚：

1. **SHA 逐字一致**，说明本地这份字节就是台账登记的那一份，没有版本漂移。
2. `platforms=kg/kw/mg/tx/wy` 是脚本自己在 `inited` 事件里声明的，不是产品认可的可用平台列表。
3. `elapsed_ms=2530` 主要是 QuickJS context 首次创建 + 脚本求值的耗时，不是网络耗时（全程无真实网络）。

### 3.2 为什么 12 个候选没有字节

本地 `src/androidHostTest/resources/third-party/` 里只有 15 个脚本，与用户点名的 13 个交集只有 `yuningxi.js`。
其余 12 个**从未下载到本地**。探测器对这种情况的处理是 `bytesNotAvailable()`（`:148`），
显式返回 `fileSize = 0`、`actualSha256 = ""`、`verdict = NOT_RUN`——不下载、不占位、不编造。

用例 `missing bytes are reported instead of faked` 断言的就是这一点：宁可报告「没跑」，也不给假结论。

## 4. 交付物四：验证记录

### 4.1 测试用例

| 套件 | 类 | 用例 | 失败 |
| --- | --- | --- | --- |
| `:provider:lxruntime:desktopTest` | 14 | 120 | 0 |
| `:provider:lxruntime:testAndroidHostTest` | 12 | 108 | 0 |
| `:provider:sourceupdate:desktopTest` | 23 | 157 | 0 |

`QuarantineProbeTest` 的 19 个用例分四组：

| 组 | 用例 |
| --- | --- |
| 兼容性 | 健康脚本 `RUNTIME_COMPATIBLE`、无 `inited` 判初始化失败、无 `request` 处理器判 `PARTIAL`、`inited` 报失败 |
| 字节门禁 | SHA 失配、超体积、混淆静态阻断、会员绕过静态阻断、未声明域名不阻断 |
| 能力探测 | 社区 `search` 可派发并解析、标准 `musicUrl` 走产品 API 解析 |
| 隔离与生命周期 | 空白名单不发请求、已声明域名被 MockEngine 拦截、异步响应不可见（已知限制）、两个候选不共享全局、初始化失败仍关闭、新版本不复用旧 SHA、凭据不入错误、缺失字节不伪造 |

### 4.2 编译目标

| 目标 | 结果 |
| --- | --- |
| `:provider:lxruntime:compileAndroidMain` | 通过 |
| `:provider:lxruntime:compileKotlinIosArm64` | 通过 |
| `:provider:lxruntime:compileKotlinIosSimulatorArm64` | 通过 |
| `:provider:lxruntime:compileTestKotlinIosArm64` | 通过 |
| `:provider:lxruntime:compileTestKotlinIosSimulatorArm64` | 通过 |

iOS 目标在 Windows 上可以完成 **klib 编译**（Kotlin/Native 支持交叉编译），只有最终链接成 framework 需要 macOS。
因此本轮能验证「iOS 源码可编译」，不能验证「iOS 可运行」。

### 4.3 顺带修掉的既有缺陷

`LxTimerTest.kt` 位于 `commonTest`，却用了 JVM 专有的 `synchronized`（原 `:52`、`:54`），
导致 `compileTestKotlinIosSimulatorArm64` 直接编译失败——这是仓库既有问题，与 K6.1 无关，但不修就无法完成
「iOS 测试源码编译」这一验收项。

改法是最小替换：`synchronized(lock)` → `kotlin.concurrent.atomics.AtomicInt`（Kotlin 2.4.10 提供），
语义等价（计数递增与读取都是原子的），且跨平台可用。改动仅限 `CountedClient` 这一个私有类，未触碰任何测试断言。

## 5. 已知限制（必须如实记录）

1. **异步响应拿不到返回值。** `dispatchForAudit` 的模块虽然用了 top-level await，但 QuickJS 的 `evaluate`
   在宿主网络回调完成前就返回，读到的结果仍是 `null`。因此「派发成功」只能证明请求被**发起**，不能证明拿到响应。
   同步 Promise 的处理器不受影响。已固化为用例 `audit dispatch does not surface an asynchronous response`，
   避免后续误读为「探测失败」。
2. **12 个候选未实际探测。** 没有字节就没有结论，本报告不对它们的兼容性做任何推测。
3. **`RUNTIME_COMPATIBLE` 不等于可播放。** 它只覆盖「加载 + 初始化 + 注册处理器」，
   不覆盖真实搜索、真实解析、真实播放。按既有分级属于 `LX_RUNTIME_LOAD` / `SIMULATED_INIT` 级，**不是** `REAL_*` 级。
4. **探测不改台账。** 用例断言探测前后 `CommunitySourceRegistry` 的全部状态逐项一致，
   且没有任何候选被推进到 `ELIGIBLE_FOR_CONTROLLED_TEST`。隔离结论原样保留。

## 6. 复现方式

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
