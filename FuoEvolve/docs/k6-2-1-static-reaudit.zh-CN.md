# K6.2.1 社区音源静态审查纠偏与默认接入资格体系

> 日期：2026-12-13　基线：`c51ff1ec24884ce1d5952518a7f43d1f2c016993`
> 分支：`work/android-community-discovery`
> 性质：**静态审查纠偏 + 准入状态模型 + 默认启用资格模型**。
> 本阶段**未执行任何第三方脚本**，未做真实搜索、URL 解析、音频请求或播放。
>
> ⚠️ **V6 与忆音的结论已在 K6.2.2 修正**：它们只是「未逐行审计」「域名未审查」，
> 属流程缺口，状态由 `STATIC_BLOCKED` 改为 `STATIC_NEEDS_REVIEW`。
> 其余 6 条实质风险结论不变。以
> [k6-2-2-user-intent-and-admission.zh-CN.md](k6-2-2-user-intent-and-admission.zh-CN.md) 为准。

## 0. 结论先行

- **K6.2 的静态审查方法本身是错的**：`allowedHosts = SourceStaticPolicy.extractHosts(text)`
  把脚本自己声明的域名当白名单，`undeclared-host` 永远不可能命中。
- 换成独立审查目录后，**K6.2 判为 CLEAN 的 3 个候选全部被推翻**：
  玉宁熙、溯音、忆音 —— 8/8 复核后均为 `STATIC_BLOCKED`。
- 玉宁熙最典型：**正式策略到现在仍判 CLEAN**（脚本 0 个字面量域名，连 `undeclared-host`
  都没得比），真正拦住它的是本阶段新增的结构化混淆检测（1,757 个 `'0x…'` 字符串表）。
  这说明「静态提取不到域名 ≠ 安全」不能靠一条规则解决，必须有独立检测项。
- 8 份里 **6 份有实质风险**（会员绕过 / 卡密 / 混淆 / 内嵌凭据），
  **2 份只是流程缺口**（V6 超限未逐行审计、忆音域名未审查）—— 两者必须分开说。
- 13 条准入状态：`STATIC_BLOCKED` 8 条、`SOURCE_NOT_FOUND` 5 条，
  **没有任何候选进入 `STATIC_CLEAN_QUARANTINED` 及以上**，`DEFAULT_ELIGIBLE` = **0**。
- 判定 **PASS**（本阶段七项要求逐条满足），但 **PASS 只代表纠偏做完了，
  不代表任何社区音源可用**。

一句话：**上一轮说「有三个是干净的」，这一轮把「凭什么说它干净」查清楚了 —— 凭据不成立。**

## 1. 任务 A：修复域名白名单自授权

### 1.1 缺陷

```kotlin
// K6.2（错）
val hosts = SourceStaticPolicy.extractHosts(text)
val scan = SourceStaticPolicy.scan(text, allowedHosts = hosts)
```

`extractHosts` 读的是**被审查脚本自己**。脚本只要把域名写进自己文件里，就自动获得白名单资格，
`undeclared-host` 这条 BLOCK 规则在结构上不可能命中。这不是阈值松，是取证方法失效。

### 1.2 修复

新增 `CommunityDomainAudit`（`provider/sourceupdate/commonMain/…/CommunityDomainAudit.kt`）：

| 概念 | 作用 |
|---|---|
| `ReviewedHost` | 一条域名清单项：主机名 + 用途 + 证据 + 处置（`ALLOW`/`DENY`/`PENDING`） |
| `CandidateDomainAudit` | 一个候选的清单 + 审查状态 + **不可枚举原因** |
| `CommunityDomainAudit.whitelistFor(id)` | **唯一**白名单来源，只有 `REVIEWED` + `ALLOW` 才生效 |
| `CommunityDomainGate.evaluate(id, text)` | 把「独立目录」和「被扫描脚本」隔离，产出可写进报告的结论 |

四条硬约束：

1. 白名单只能来自 `CommunityDomainAudit`，**不能来自被扫描脚本**；
2. 静态提取到的域名只作**清单**（默认 `PENDING`），登记 ≠ 授权；
3. 取不到域名（混淆 / 运行时拼接 / 超限未审计）必须写进 `dynamicHostNote`，
   **不能因为「没提取到」就认为没有风险**；
4. 本阶段 13 条全部 `PENDING_REVIEW`，所以 `whitelistFor` **对全部候选返回空集**。

### 1.3 修复前后对照

| 候选 | K6.2 白名单 | 脚本内域名数 | K6.2 `undeclared-host` | K6.2.1 白名单 | K6.2.1 `undeclared-host` |
|---|---|---|---|---|---|
| 长青 | 脚本自取 | 1 | 不可能命中 | 空 | **命中**（13413.kstore.vip） |
| 星澜 | 脚本自取 | 14 | 不可能命中 | 空 | **命中**（14 个，含 2 个裸 IP） |
| 全豆要 | 脚本自取 | 12 | 不可能命中 | 空 | **命中**（12 个后端） |
| 玉宁熙 | 脚本自取 | **0**（混淆） | 无域名可比 | 空 | 仍不命中 → 由审计层混淆检测拦下 |
| 溯音 | 脚本自取 | 2 | 不可能命中 | 空 | **命中** |
| 音乐下载器 V6 | 脚本自取 | 不可枚举 | 未扫描（超限） | 空 | 未扫描（超限） |
| 忆音 | 脚本自取 | 1 | 不可能命中 | 空 | **命中**（music.3e0.cn） |
| Fish-Music | 脚本自取 | 3 | 不可能命中 | 空 | **命中** |

### 1.4 新增的两个审计层检测项

正式 `SourceStaticPolicy` **一行未改**（规则、阈值、判定顺序都没动）。缺的两类风险放在审计层：

| 检测项 | 为什么正式规则抓不到 | 本阶段命中 |
|---|---|---|
| `structured-obfuscation` | `obfuscated` 只数 `_0x[0-9a-f]{2,}`；玉宁熙用中文标识符 + `'0x…'` 字符串表，计数为 **0** | 长青（219）、玉宁熙（1,757） |
| `hardcoded-credential` | 正式规则只查卡密（`card-key`），没有 API Key / Token / Secret 条目 | 星澜（3 处）、溯音（1 处） |

## 2. 任务 B：8 份脚本重新扫描

白名单统一为空集，`SourceStaticPolicy` 规则不变，另外跑审计层检测。

| # | 候选 | K6.2 结论 | K6.2.1 策略判定 | 策略规则命中 | 审计层追加 | 域名结论 | 白名单 | 最终 |
|---|---|---|---|---|---|---|---|---|
| 1 | 长青 | STATIC_BLOCKED | BLOCKED | membership-bypass, obfuscated, **undeclared-host** | structured-obfuscation | 无独立审查 | 0 | STATIC_BLOCKED |
| 2 | 星澜 | STATIC_BLOCKED | BLOCKED | card-key, xhr, **undeclared-host** | **hardcoded-credential ×3** | 无独立审查 | 0 | STATIC_BLOCKED |
| 3 | 全豆要 | STATIC_BLOCKED | BLOCKED | membership-bypass, **undeclared-host** | 无 | 无独立审查 | 0 | STATIC_BLOCKED |
| 4 | 玉宁熙 | **STATIC_CLEAN_QUARANTINED** | **CLEAN** | 无 | **structured-obfuscation** | 无独立审查（0 域名，不可枚举） | 0 | **STATIC_BLOCKED** |
| 5 | 溯音 | **STATIC_CLEAN_QUARANTINED** | BLOCKED | **undeclared-host** | **hardcoded-credential** | 无独立审查 | 0 | **STATIC_BLOCKED** |
| 6 | 音乐下载器 V6 | STATIC_BLOCKED | BLOCKED | oversized | 未执行（未逐行审计） | 不可枚举（超限） | 0 | STATIC_BLOCKED |
| 7 | 忆音 | **SOURCE_OBTAINED_UNVERIFIED** | BLOCKED | **undeclared-host** | 无 | 无独立审查 | 0 | **STATIC_BLOCKED** |
| 8 | Fish-Music | STATIC_BLOCKED | BLOCKED | obfuscated, **undeclared-host** | 无 | 无独立审查 | 0 | STATIC_BLOCKED |

字节级复核输出（`provider/sourceupdate/build/k6-2-1-static-report.txt`，8 行全部 `whitelist=0`）：

```
id=yuningxi  bytes=144621   policy=CLEAN   rules=none                audit=structured-obfuscation  whitelist=0  outcome=STATIC_BLOCKED
id=suyin     bytes=17656    policy=BLOCKED rules=undeclared-host      audit=hardcoded-credential    whitelist=0  outcome=STATIC_BLOCKED
id=yiyin     bytes=1498     policy=BLOCKED rules=undeclared-host      audit=none                    whitelist=0  outcome=STATIC_BLOCKED
id=music-downloader-v6 bytes=1822744 policy=BLOCKED rules=oversized  audit=none  domain=DYNAMIC_HOST_UNRESOLVED whitelist=0
```

### 2.1 玉宁熙：为什么正式策略到现在还是 CLEAN

脚本里 **0 个字面量域名**，全部由字符串表在运行时还原。`extractHosts` 返回空集，
`undeclared-host` 就没有比对对象，规则自然不命中 —— 这不是规则写错，是这类写法
**只能靠「结构」判断，不能靠「域名」判断**。

所以本阶段加了 `structured-obfuscation`：`'0x…'` 字符串表常量 ≥ 200 即判 BLOCK。
玉宁熙有 1,757 个，长青有 219 个。

> 这条也说明：**「静态 CLEAN」永远不等于「安全」**。K6.2 把 CLEAN 写进报告时，
> 缺的正是这一层判断。

### 2.2 星澜：新查出 3 处内嵌凭据

`apiKey`、`SECRET_KEY`、`token` 三个常量直接写在脚本里。K6.2 只报了 `card-key`（卡密），
没报这三处 —— 因为正式规则里根本没有「内嵌凭据」这一条。报告只记录变量名与长度，
**不输出凭据值**。

### 2.3 音乐下载器 V6：体积超限 ≠ 恶意行为

| | 结论 |
|---|---|
| 已知事实 | 1,822,744B，超过 `SourceStaticPolicy` 默认 1MB 上限 |
| 能说的 | 未逐行审计，域名清单无法建立，凭据检测未执行 |
| 不能说的 | 「发现恶意行为」「确认有会员绕过」「确认没有凭据」 |
| 处理 | 判 `STATIC_BLOCKED`，风险类别只记 `OVERSIZED_UNAUDITED`；**未放宽体积限制** |

### 2.4 溯音：历史硬编码凭据问题确认存在

K6.2 曾判 CLEAN，但脚本第 11 行就是 `const QQ_API_KEY = 'oiapi-…'`（值已脱敏）。
这是 K6.1 报告里提到的「历史硬编码凭据问题」的实证。本阶段无会员绕过命中，
但凭据内嵌本身足以判 BLOCK。

### 2.5 忆音：唯一的「纯流程缺口」

全文 1,498B、无混淆、无凭据、无会员绕过，只实现 `musicUrl`、没有 `search`。
唯一阻断原因是 `music.3e0.cn` 未经独立审查 —— 这条一旦人工审过，它是最可能走到
`STATIC_CLEAN_QUARANTINED` 的候选（但本阶段不预设结论）。

## 3. 13 个候选最新准入状态

准入状态定义见 §5.1，数据来自 `CommunityAdmissionLedger`。

| # | 候选 | 稳定 ID | 准入状态 | 实质风险 | 流程缺口 | 说明 |
|---|---|---|---|---|---|---|
| 1 | 长青 | `changqing` | `STATIC_BLOCKED` | 会员绕过 + 混淆 | 域名未审查 | SHA 一致，仍阻断 |
| 2 | 星澜 | `stellarwave` | `STATIC_BLOCKED` | 卡密 + 内嵌凭据 ×3 | 域名未审查（14 个） | SHA 一致，仍阻断 |
| 3 | 元力菌反编译版 | `yuanli-decompiled` | `SOURCE_NOT_FOUND` | — | 无来源 | 反编译版，无原始地址 |
| 4 | 念心 | `nianxin` | `SOURCE_NOT_FOUND` | — | 无来源 | 原地址 404，镜像版本不同 |
| 5 | 全豆要 | `qdy` | `STATIC_BLOCKED` | 会员绕过 | 域名未审查（12 个） | SHA 一致，仍阻断 |
| 6 | LX-玉宁熙 | `yuningxi` | `STATIC_BLOCKED` | 混淆（1,757 处字符串表） | 域名不可枚举 | K6.2 CLEAN 被推翻 |
| 7 | 墨澜音乐源 | `molan` | `SOURCE_NOT_FOUND` | — | 无来源 | 原地址 404，镜像版本不同 |
| 8 | 星海音乐源 | `xinghai` | `SOURCE_NOT_FOUND` | — | 无来源 | 原地址 404，镜像体积不同 |
| 9 | 溯音 | `suyin` | `STATIC_BLOCKED` | 内嵌 API Key | 域名未审查（2 个） | K6.2 CLEAN 被推翻 |
| 10 | 音乐下载器 V6 | `music-downloader-v6` | `STATIC_BLOCKED` | — | 超限未逐行审计 | 未放宽体积限制 |
| 11 | 忆音 | `yiyin` | `STATIC_BLOCKED` | — | 域名未审查（1 个） | 无实质风险命中 |
| 12 | 统一音乐源 | `tongyi` | `SOURCE_NOT_FOUND` | — | 无来源 | 未找到可验证来源 |
| 13 | Fish-Music | `fish-music` | `STATIC_BLOCKED` | 混淆（47,587 处 `_0x`） | 域名未审查（3 个） | SHA 一致，仍阻断 |

统计：`STATIC_BLOCKED` 8、`SOURCE_NOT_FOUND` 5、其余状态 0。

## 4. 许可证与授权情况

| 候选 | 来源仓库 | 许可证证据 | 能否用于分发/内置 | 结论 |
|---|---|---|---|---|
| 长青 | `wzh15802/lxmusic`（镜像） | 无 LICENSE 文件 | **否** | `LICENSE_UNVERIFIED` 条件不满足 |
| 星澜 | `pdone/lx-music-source`（镜像） | 仓库未声明 | **否** | 同上 |
| 全豆要 | `pdone/lx-music-source`（镜像） | 仓库未声明 | **否** | 同上 |
| 玉宁熙 | `pdone/lx-music-source`（镜像） | 仓库未声明 | **否** | 同上 |
| 溯音 | `pdone/lx-music-source`（镜像） | 仓库未声明 | **否** | 同上 |
| Fish-Music | `pdone/lx-music-source`（镜像） | 仓库未声明 | **否** | 同上 |
| 音乐下载器 V6 | `guoyue2010/lxmusic-`（合集） | 仓库级 Apache-2.0 | **待确认** | 脚本作者归属未确认，不视为授权 |
| 忆音 | `guoyue2010/lxmusic-`（合集） | 仓库级 Apache-2.0 | **待确认** | 同上 |
| 元力菌/念心/墨澜/星海/统一 | 无 | 无 | **否** | 无来源 |

结论：**13 条里没有任何一条拿到「适用于本项目使用方式」的授权证据**。
SHA 与台账一致只能证明「是同一份字节」，不能证明「有权分发」。

## 5. 任务 C：统一准入状态与状态机

### 5.1 13 个状态（`AdmissionStatus`）

```
SOURCE_NOT_FOUND → SOURCE_UNVERIFIED → LICENSE_UNVERIFIED
  → STATIC_BLOCKED / STATIC_NEEDS_REVIEW / STATIC_CLEAN_QUARANTINED
  → RUNTIME_COMPATIBLE → REAL_SEARCH_PASSED → REAL_RESOLVE_PASSED
  → REAL_AUDIO_RESPONSE_PASSED → REAL_PLAYBACK_PASSED → DEFAULT_ELIGIBLE
  （任何一步都可以 → REJECTED，REJECTED 为终态）
```

两条独立约束，缺一不可：

- **结构约束**：目标状态必须在 `AdmissionPolicy.allowedNext` 里；
- **证据约束**：目标状态要求的 15 类证据必须全部具备。

关键转换（`AdmissionPolicy` 里写死，有测试保护）：

| 从 | 允许到 | 说明 |
|---|---|---|
| `STATIC_BLOCKED` | **只有 `REJECTED`** | 重新下载 / 重新扫描不构成解除理由 |
| `STATIC_CLEAN_QUARANTINED` | `RUNTIME_COMPATIBLE` / `REJECTED` | 必须带 `LICENSE_EVIDENCE` + `INDEPENDENT_DOMAIN_REVIEW` |
| `DEFAULT_ELIGIBLE` | `REJECTED` | 可撤销，不可由别处跳入 |

### 5.2 四条不许跨越的等价关系（都有测试）

| 不许 | 证据上怎么区分 |
|---|---|
| SHA 一致 = 授权 | `LEDGER_SHA_MATCH` 与 `LICENSE_EVIDENCE` 是两条独立证据；台账里 6 条有前者、**0 条有后者** |
| 静态 CLEAN = 安全 | `NO_BLOCK_RULE` 之外还要 `INDEPENDENT_DOMAIN_REVIEW` |
| 加载成功 = 搜索成功 | `RUNTIME_LOAD_OK` ≠ `REAL_SEARCH_OK`，各占一级 |
| 播放成功 = 可以默认启用 | 还要 `PLATFORM_DEVICE_OK` + `KILL_SWITCH_READY` |

## 6. 任务 D：默认启用资格模型

### 6.1 13 项资格要求（`DefaultRequirement`）

1. `VERIFIABLE_ORIGIN` 可验证的原作者来源
2. `LICENSE_FOR_APP_USE` 适用于本项目使用方式的授权
3. `SHA_MATCHES_REVIEWED_FILE` SHA 与已审核文件一致
4. `STATIC_REVIEW_PASSED` 静态审查通过（**扫过 + 无 BLOCK**，两个条件）
5. `ALL_HOSTS_INDEPENDENTLY_REVIEWED` 所有实际域名经独立审核
6. `NO_ACCESS_CONTROL_BYPASS` 无会员/付费/登录绕过
7. `RUNTIME_TEST_PASSED` 隔离 Runtime 通过
8. `REAL_SEARCH_PASSED` / `REAL_RESOLVE_PASSED` / `REAL_AUDIO_RESPONSE_PASSED` /
   `REAL_PLAYBACK_PASSED` 四级真实链路分别通过
9. `PLATFORM_DEVICE_VERIFIED` 目标平台构建与设备验证
10. `KILL_SWITCH_READY` 可立即禁用并回退

刻意做成**一对一映射、全有或全无**，不打分：打分会让「差一点」变成「差不多」。

### 6.2 当前评估结果

| 项 | 值 |
|---|---|
| `DefaultEligibilityEvaluator.evaluateAll().size` | 13 |
| 满足全部 13 项的候选 | **0** |
| `defaultExecutableIds()` | **空列表** |
| 缺口最少的候选 | 忆音（仍缺来源、授权、域名审查、运行时与真实链路 9 项） |

`defaultExecutableIds()` 为空**是正确结果**，不是没做完。

## 7. 任务 E：默认启动产品架构（检查 + 设计，未改启动行为）

### 7.1 现状链路

```
AppSettings.enabledProviderIds（持久化）
  → AndroidLegacySettingsLoader / 设置仓库
  → ProviderCatalogFeature.initialize() → normalizedEnabledProviderIds()
  → KotlinProviderRepository.updateEnabledProviders()
  → 搜索/播放只遍历 enabledProviderIds
```

远端社区清单（`sources.json`）**不参与**这条链路：它只影响发现页展示，
不写 `enabledProviderIds`。这一点是好的，必须保住。

### 7.2 查出的 4 个缺陷（本阶段只记录，不修）

| # | 位置 | 问题 | 后果 |
|---|---|---|---|
| 1 | `androidApp/…/AndroidAppSettingsStore.kt:31` | `readStringSet(KEY_ENABLED_PROVIDER_IDS).ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS }` | 用户把音源**全关**，下次启动全部被打开 |
| 2 | `feature/providercatalog/…/ProviderCatalogFeature.kt:280` | `if (configured.isNotEmpty()) return configured`，否则回落默认集 | 同上，且会把回落结果写回设置 |
| 3 | `shared/…/provider/KotlinProviderRepository.kt:80` | `updateEnabledProviders` 的 `.ifEmpty { DEFAULT_ENABLED_PROVIDER_IDS.intersect(...) }` | 传空集等于「恢复默认」，而不是「全部关闭」 |
| 4 | `shared/…/source/SourceUpdateHost.kt:71-79` | `enableLxProviderIfNeeded()` 在目录装上脚本后把 `lxscript` 加回 `enabledProviderIds` | 用户手动关掉 `lxscript`，装个脚本又被打开 |

根因是同一个：**「从没配置过」和「用户显式关掉」在数据上无法区分**。

### 7.3 目标设计（下一阶段实施）

1. 新增持久化意图标记（如 `providerSelectionUserControlled`）：
   - `false` → 首次安装，按默认集初始化；
   - `true` → **完全尊重存储值，包括空集**。
2. `normalizedEnabledProviderIds` 增加该标记参数，空集不再回落默认。
3. `enableLxProviderIfNeeded` 只在「用户从未显式操作过 lxscript」时生效。
4. 默认执行列表唯一来源是 `DefaultEligibilityEvaluator.defaultExecutableIds()`；
   远端清单与历史启用状态只能被拒绝（`DefaultProviderSelectionPolicy.select`）。

### 7.4 为什么本阶段不改启动行为

- 本阶段定位是「静态审查纠偏 + 资格模型」，改设置语义会动到升级用户的启动体验；
- 改 `AppSettings` schema 需要连带改 Android / Desktop 两套持久化与迁移，
  属于独立变更，混进来会污染这次审查；
- 已用纯逻辑模型 + 测试把规则钉住（`DefaultProviderSelectionPolicy`），
  下一阶段接线时行为已被测试定义好。

### 7.5 选择策略（已实现，纯逻辑）

```kotlin
DefaultProviderSelectionPolicy.select(
    eligibleProviderIds, userDisabledProviderIds,
    remoteCatalogProviderIds, previouslyEnabledProviderIds,
)
```

| 规则 | 测试 |
|---|---|
| 只有合格来源能进可执行列表 | `selectionOnlyIncludesEligibleProviders` |
| 用户关掉的永不恢复 | `userDisabledIsNeverRestored` |
| 远端清单不能扩大列表 | `remoteCatalogCannotAddExecutable` |
| 历史启用状态不继承 | `previouslyEnabledIsNotInherited` |
| 空输入不崩溃 | `emptyInputIsSafe` |

## 8. 自动化测试

### 8.1 新增测试类

| 测试类 | 用例 | 覆盖 |
|---|---|---|
| `CommunityDomainAuditTest` | 13 | 脚本不能自授权、未声明域名必命中 BLOCK、动态拼接不判安全、无域名但有网络调用要标记、超限无清单、审查完成才能开闸、PENDING/DENY 不进白名单 |
| `CommunityStaticReauditTest` | 15 | 3 个 CLEAN 全部推翻、结构化混淆（无 `_0x`）可检出、正常代码不误报、凭据检出且脱敏、V6 超限≠恶意、白名单恒空、SHA 不被静默替换、流程缺口与实质风险分组 |
| `CommunityAdmissionTest` | 15 | 13 条齐全、无人 DEFAULT_ELIGIBLE、BLOCKED 不能跳 RUNTIME、CLEAN 不能跳 DEFAULT、缺证据被拒、REJECTED 终态、证据要求单调递增 |
| `DefaultEligibilityTest` | 12 | 无人合格、默认列表为空、13 项缺口、只选合格、用户关闭不恢复、远端不能加、空输入安全、资格与准入状态一致 |
| `CommunityDiscoveryControllerTest` 新增 | 3 | 复核文案不含批准/安装、K6.2 CLEAN 不再显示为干净、每条都带独立域名结论 |

### 8.2 实际执行结果

| 套件 | 类 | 用例 | 失败 | 错误 |
|---|---|---|---|---|
| `:provider:sourceupdate:desktopTest` | 29 | **224** | 0 | 0 |
| `:shared:desktopTest` | 86 | **398** | 0 | 0 |
| `:provider:lxruntime:desktopTest` | 14 | **136** | 0 | 0 |
| `:provider:lxruntime:testAndroidHostTest` | 12 | **124** | 0 | 0 |

合计 **882** 用例、0 失败。sourceupdate 由 169 → 224（+55），shared 由 395 → 398（+3）。

## 9. Android / iOS 编译

| 目标 | 结果 |
|---|---|
| `:provider:sourceupdate:compileAndroidMain`（`--rerun-tasks`） | 通过 |
| `:shared:compileAndroidMain`（`--rerun-tasks`） | 通过 |
| `:provider:sourceupdate:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:shared:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:shared:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |

`:provider:lxruntime` 本阶段**无代码改动**，未重新跑其 iOS 目标。
iOS 只验证到 **klib 编译**；Windows 上没有 macOS 工具链，**未做 framework link**，
不能写成「iOS 验收通过」。

## 10. 修改文件

| 文件 | 改动 |
|---|---|
| `provider/sourceupdate/…/CommunityDomainAudit.kt` | 新增：域名独立审查目录 + 域名门禁 + 动态域名检测 |
| `provider/sourceupdate/…/CommunityStaticReaudit.kt` | 新增：复核器 + 8 份脚本的复核记录 + 风险分类 |
| `provider/sourceupdate/…/CommunityAdmission.kt` | 新增：13 状态准入链 + 15 类证据 + 状态机 + 13 条台账 |
| `provider/sourceupdate/…/DefaultEligibility.kt` | 新增：13 项默认资格 + 评估器 + Provider 选择策略 |
| `provider/sourceupdate/…/CommunityAuditCatalog.kt` | `AuditCandidateEntry` 增加 `k621` 字段 |
| `provider/sourceupdate/src/commonTest/…/CommunityDomainAuditTest.kt` | 新增 13 用例 |
| `provider/sourceupdate/src/commonTest/…/CommunityStaticReauditTest.kt` | 新增 15 用例 |
| `provider/sourceupdate/src/commonTest/…/CommunityAdmissionTest.kt` | 新增 15 用例 |
| `provider/sourceupdate/src/commonTest/…/DefaultEligibilityTest.kt` | 新增 12 用例 |
| `provider/sourceupdate/src/desktopTest/…/K62StaticAuditHarness.kt` | 改为独立白名单 + 断言白名单为空 + 输出 K6.2.1 报告 |
| `shared/…/community/CommunityDiscoveryController.kt` | 新增 `k621Label` / `k621RiskLabel` |
| `shared/…/community/CommunityDiscoveryScreen.kt` | 审计行与详情改为显示复核结论，保留 K6.2 原结论作对照 |
| `shared/src/commonTest/…/CommunityDiscoveryControllerTest.kt` | 新增 3 用例 |
| `docs/k6-2-1-static-reaudit.zh-CN.md` | 本报告 |
| `docs/README.md` | 文档索引 |

**`SourceStaticPolicy` / `CandidateNetworkPolicy` / `LxUrlSafety` / Gateway 零改动。**

## 11. 完成判定：PASS

| 要求 | 结果 |
|---|---|
| 域名自授权缺陷修复 | ✅ 白名单只来自独立目录，13 条全部为空 |
| 8 份脚本重新审查 | ✅ §2，字节级复核报告 8 行 |
| 13 项状态准确 | ✅ §3，8 BLOCKED + 5 SOURCE_NOT_FOUND |
| 准入状态转换有测试保护 | ✅ 15 用例，跳级必失败 |
| 默认启用资格模型完整 | ✅ 13 项要求 + 评估器 + 测试 |
| 不合格来源无法进入默认执行列表 | ✅ `defaultExecutableIds()` 为空，远端清单无法扩大 |
| 测试与编译通过 | ✅ 882 用例 0 失败；Android + iOS klib 编译通过 |

**PASS 只代表本阶段纠偏完成。K6.2.1 完成不代表任何社区音源已经获准默认启动**，
必须经过独立代码审查后，才能启动 K6.3 隔离 Runtime 测试。

## 12. 仍未解决的问题

1. **域名审查需要人来签字**：13 条的清单已备好，但 `REVIEWED` 必须由独立审查人确认，
   我不能替脚本自己给自己开清白证明 —— 那正是本阶段要修的错。
2. **5 个候选仍无字节**：元力菌反编译版、念心、墨澜、星海、统一音乐源。
   需要原始文件或可验证的作者发布页。
3. **授权证据 0 条**：pdone / wzh15802 无 LICENSE；guoyue2010 是仓库级 Apache-2.0，
   脚本作者归属未确认。在拿到授权前，不应分发或内置任何一份。
4. **V6 未逐行审计**：1.82MB 超限。是否提高扫描上限属于策略变更，本阶段未自行放宽。
5. **Task E 的 4 个缺陷未修**：属设置语义与启动行为变更，需独立变更与升级迁移测试。
6. **玉宁熙这类写法仍是盲区**：如果混淆既不用 `_0x` 也不用 `'0x…'` 字符串表
   （例如纯算术编码），现有两层检测都可能漏。这需要更强的静态分析，不是加正则能解决的。
7. **`hardcoded-credential` 是正则黑名单**：只覆盖 `api_key` / `token` / `secret` 这类命名，
   改变量名就漏。它提高门槛，不构成「无凭据」的证明。
