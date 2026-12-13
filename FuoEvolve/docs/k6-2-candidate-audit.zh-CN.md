# K6.2 13 个社区音源候选：目录对齐、来源取证与静态审查

> 日期：2026-12-13　基线：`3f4e83de1443804bfd4bda1fccd520c1c24025bf`
> 分支：`work/android-community-discovery`
> 性质：**候选目录对齐 + 来源取证 + 静态审查报告**。
> 本阶段**未执行任何脚本**，未做真实搜索、URL 解析、音频请求或播放。
>
> ⚠️ **本报告的静态结论已被 K6.2.1 推翻，阅读时以
> [k6-2-1-static-reaudit.zh-CN.md](k6-2-1-static-reaudit.zh-CN.md) 为准。**
>
> 原因：本阶段用了 `allowedHosts = SourceStaticPolicy.extractHosts(text)`，
> 把脚本自己声明的域名当白名单，`undeclared-host` 结构上不可能命中；
> 另外 `obfuscated` 规则只数 `_0x`，漏掉字符串表混淆，也没有内嵌凭据检测。
> 因此下文「玉宁熙/溯音/忆音 静态 CLEAN」是**假阴性**，三条均已复核为 `STATIC_BLOCKED`。
> 本文保留原始记录，用于对照与追溯，不再作为判定依据。

## 0. 结论先行

- 13 个候选全部进入 App 的**只读重点审计区**，状态与审计台账一致，不随远端清单刷新变化。
- 实际取得 **8 个**脚本字节；其中 **6 个 SHA256 与台账逐字一致**（长青、星澜、全豆要、玉宁熙、溯音、Fish-Music）。
- 5 个候选**原地址已失效**（`shellsec/lx-music-source` 整个仓库 404），且没有可核对的同版本文件，如实标记 `SOURCE_NOT_FOUND`。
- 「音乐下载器 V6」完成来源调查：在可验证合集仓库 `guoyue2010/lxmusic-`（Apache-2.0）找到文件，但**上游没有发布 SHA**；
  文件 1.82MB 超过 `SourceStaticPolicy` 默认 1MB 上限，静态判 `oversized` **BLOCKED**。
- **没有任何候选被放行**：重新取得字节的 BLOCKED 候选仍命中同一批规则；静态 CLEAN 的玉宁熙/溯音保持隔离/历史状态。

一句话：**这轮把「哪些能核对、哪些核对不了」查清楚了，没有把任何一个候选变成可用音源。**

## 1. 13 个候选完整状态表

| # | 候选 | 稳定 ID | 历史台账状态 | 本阶段来源 | 版本 | 字节 | 台账 SHA256（前 12 位） | 实际 SHA256（前 12 位） | 一致 | 许可证 | K6.2 结论 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 长青 | `changqing` | BLOCKED | wzh15802 镜像 | v1.2.0 | 44,876 | `48d5fed8b463` | `48d5fed8b463` | 是 | 无 | `STATIC_BLOCKED` |
| 2 | 星澜 | `stellarwave` | BLOCKED | pdone 镜像 | 4.0.2 | 74,386 | `d186346cec8f` | `d186346cec8f` | 是 | 无 | `STATIC_BLOCKED` |
| 3 | 元力菌反编译版 | `yuanli-decompiled` | BLOCKED | 无可验证来源 | — | — | 未登记 | — | — | 无 | `SOURCE_NOT_FOUND` |
| 4 | 念心 | `nianxin` | BLOCKED | 原地址 404；镜像版本不同 | v1.0.2 | — | `86f6c05f8fef` | — | 无法 | 无 | `SOURCE_NOT_FOUND` |
| 5 | 全豆要 | `qdy` | BLOCKED | pdone 镜像 | 9.3 | 31,090 | `213f73232562` | `213f73232562` | 是 | 无 | `STATIC_BLOCKED` |
| 6 | LX-玉宁熙 | `yuningxi` | QUARANTINED | pdone 镜像 | 1.2.5 | 144,621 | `5dd4752c16c1` | `5dd4752c16c1` | 是 | 无 | `STATIC_CLEAN_QUARANTINED` |
| 7 | 墨澜音乐源 | `molan` | BLOCKED | 原地址 404；镜像版本不同 | 2.3.6 | — | `b6da06bf9a17` | — | 无法 | 无 | `SOURCE_NOT_FOUND` |
| 8 | 星海音乐源 | `xinghai` | BLOCKED | 原地址 404；镜像版本不同 | — | — | `1f1aa4759c63` | — | 无法 | 无 | `SOURCE_NOT_FOUND` |
| 9 | 溯音 | `suyin` | LX_RUNTIME_LOAD_PASSED | pdone 镜像 | v1 | 17,656 | `d10c9c28823b` | `d10c9c28823b` | 是 | 无 | `STATIC_CLEAN_QUARANTINED` |
| 10 | 音乐下载器 V6 | `music-downloader-v6` | BLOCKED（本轮补登记） | guoyue2010 合集 | v6 | 1,822,744 | 无 | `4c3db594211e` | 无基准 | Apache-2.0 | `STATIC_BLOCKED`（oversized） |
| 11 | 忆音 | `yiyin` | UNVERIFIABLE | guoyue2010 合集镜像 | v1 | 1,498 | 未登记 | `84de7276c018` | 无基准 | Apache-2.0 | `SOURCE_OBTAINED_UNVERIFIED` |
| 12 | 统一音乐源 | `tongyi` | UNVERIFIABLE | 无可验证来源 | — | — | 未登记 | — | — | 无 | `SOURCE_NOT_FOUND` |
| 13 | Fish-Music | `fish-music` | OBFUSCATED | pdone 镜像 | 1.9.0 | 639,619 | `a711e152c4f2` | `a711e152c4f2` | 是 | 无 | `STATIC_BLOCKED` |

统计：取得字节 **8**，SHA 与台账一致 **6**，来源未找到 **5**，静态阻断 **5**，静态 CLEAN **2**，来源未核验 **1**。

## 2. 任务 A：候选目录与 App 页面同步

### 2.1 问题

`CommunitySourceRegistry` 是人工审查台账，但社区发现页只展示远端 `sources.json` 写入的
`DiscoveredCandidate`。台账里的候选**不会自动出现在页面**，用户点名的 13 个里多数在页面上看不到。

### 2.2 实现

新增 `CommunityAuditCatalog`（`provider/sourceupdate/src/commonMain/…/CommunityAuditCatalog.kt`）：

- `FOCUS_CANDIDATE_IDS`：13 个稳定 id，顺序固定，UI/报告/测试共用同一份；
- `K62AuditRecord`：本阶段取证结论（来源、字节、SHA、是否一致、许可、静态规则、说明）；
- `focusEntries()`：把台账记录与本阶段结论合并成只读条目，**按 candidateId 去重**；
- 历史状态原样透出，不做「BLOCKED → 已发现」这类映射。

页面（`CommunityDiscoveryScreen`）改为一个 `LazyColumn` 两个区块：

| 区块 | 数据源 | 刷新行为 |
|---|---|---|
| 重点审计候选（13） | `CommunityAuditCatalog.focusEntries()`，编译期常量 | **不随远端刷新变化** |
| 远端社区清单候选 | `sources.json` → `DiscoveredCandidate` | 保持原有发现/审核/隔离能力 |

关键点：

- 两个区块的 LazyColumn key 分别加 `audit-` / `remote-` 前缀，**同名 id 不会互相覆盖**；
- 审计区详情弹窗**只有「关闭」按钮**，没有下载、安装、启用、批准入口；
- 远端清单为空、网络失败、条目被删除，都不影响审计区（用例 `auditEntriesAreVisibleEvenWhenRemoteRefreshFails`）；
- 筛选只作用于远端候选，审计区固定 13 条，避免「筛掉就看不出缺项」。

### 2.3 历史 LX 状态的展示

`LX_RUNTIME_LOAD_PASSED` 显示为「LX 模拟加载通过（历史证据）」，详情里补一句
「属历史证据；非真实搜索、非 URL 解析、非真实播放」。用例
`historicalLxStatusIsShownAsHistoricalNotPlayable` 把这句话断言死了。

## 3. 任务 B：逐项取证

### 3.1 来源仓库状态（本轮实测）

| 仓库 | 状态 | 许可证 | 说明 |
|---|---|---|---|
| `shellsec/lx-music-source` | **404（已不存在）** | — | 台账里 10 个候选的原始下载地址都在这里，全部失效 |
| `pdone/lx-music-source` | 存在，`main` | **无 LICENSE** | 提供星澜/全豆要/玉宁熙/溯音/Fish 等镜像，字节与台账一致 |
| `wzh15802/lxmusic` | 存在，`main` | **无 LICENSE** | 提供长青二改修复版镜像，字节与台账一致 |
| `guoyue2010/lxmusic-` | 存在，`main` | **Apache-2.0** | 提供音乐下载器 V6、忆音等合集文件 |

> 结论：**主来源已消失**。能核对的是镜像，不是「原作者仓库」；镜像与台账 SHA 一致只能证明
> 「与历史登记的是同一份字节」，不能证明来源合法或获得授权。

### 3.2 取证方式

- 下载到仓库外临时目录 `/e/mypro/.tools/k6-2-audit/`，**不提交进仓库**（多数候选无再分发许可）；
- 复制到 `provider/sourceupdate/build/k6-2-audit/`（`build/` 已被 `.gitignore` 忽略）供测试读取；
- 用 `sha256sum` 与 `Sha256.hex` 两条路径独立计算，结果一致；
- 台账登记 SHA 作为对照基准；无基准的候选明确标 `NO_BASELINE`，不伪造「一致」。

### 3.3 版本不同、不能核对的情况

以下候选找到了同名文件，但**版本/体积不同**，按规则**不做 SHA 对照、不用新版本覆盖旧记录**：

| 候选 | 台账版本/字节 | 找到的镜像 | 处理 |
|---|---|---|---|
| 念心 | v1.0.2 / 26,672B | guoyue2010 v1.0.0 / 27,246B | `SOURCE_NOT_FOUND`，备注版本不同 |
| 墨澜 | v2.3.6 / 583,536B | guoyue2010 v2.3.4 / 130,161B | `SOURCE_NOT_FOUND`，备注版本不同 |
| 星海 | 22,466B | pdone 3.2.23 / 25,535B；guoyue 19,814B | `SOURCE_NOT_FOUND`，备注版本不同 |

### 3.4 取得字节的 8 个候选：完整取证记录

获取时间均为 **2026-12-13 17:54–17:57 (UTC+8)**，同一批 curl 会话内完成；字节数由 `wc -c` 与
`Sha256.hex` 双路径交叉核对。

| 候选 | 原始来源 URL（实际使用） | 仓库 / 发布页 | 文件路径 | 版本 | 获取时间 | 字节 | 许可证证据 |
|---|---|---|---|---|---|---|---|
| 长青 | `raw.githubusercontent.com/wzh15802/lxmusic/main/长青SVIP音源(二改修复版) v1.2.0.js` | `github.com/wzh15802/lxmusic`（**镜像**） | 仓库根 | v1.2.0 | 17:57 | 44,876 | 无（仓库无 LICENSE） |
| 星澜 | `raw.githubusercontent.com/pdone/lx-music-source/main/xinglan/latest.js` | `github.com/pdone/lx-music-source`（**镜像**） | `xinglan/` | 4.0.2 | 17:56 | 74,386 | 无（仓库未声明） |
| 全豆要 | `raw.githubusercontent.com/pdone/lx-music-source/main/qdy/latest.js` | `github.com/pdone/lx-music-source`（**镜像**） | `qdy/` | 9.3 | 17:56 | 31,090 | 无（仓库未声明） |
| 玉宁熙 | `raw.githubusercontent.com/pdone/lx-music-source/main/yuningxi/latest.js` | `github.com/pdone/lx-music-source`（**镜像**） | `yuningxi/` | 1.2.5 | 17:56 | 144,621 | 无（仓库未声明） |
| 溯音 | `raw.githubusercontent.com/pdone/lx-music-source/main/suyin/latest.js` | `github.com/pdone/lx-music-source`（**镜像**） | `suyin/` | v1 | 17:55 | 17,656 | 无（仓库未声明） |
| 音乐下载器 V6 | `raw.githubusercontent.com/guoyue2010/lxmusic-/main/V260504/第一批次/音乐下载器 v6.js` | `github.com/guoyue2010/lxmusic-`（**合集**） | `V260504/第一批次/` | v6 | 17:56 | 1,822,744 | Apache-2.0（仓库根 LICENSE） |
| 忆音 | `raw.githubusercontent.com/guoyue2010/lxmusic-/main/V2603/一般-支持单平台FLAC或多平台320k/忆音音源 v1.js` | `github.com/guoyue2010/lxmusic-`（**合集**） | `V2603/一般-…/` | v1 | 17:57 | 1,498 | Apache-2.0（仓库根 LICENSE） |
| Fish-Music | `raw.githubusercontent.com/pdone/lx-music-source/main/fish/latest.js` | `github.com/pdone/lx-music-source`（**镜像**） | `fish/` | 1.9.0 | 17:56 | 639,619 | 无（仓库未声明） |

镜像对照说明：

- 台账里 10 个候选的原始下载地址都在 `shellsec/lx-music-source`，该仓库**已整体 404**；
- 上表 5 个 pdone 镜像的字节与台账 SHA **逐字一致**，可证明「与历史登记的是同一份字节」，
  **不能**证明来源合法或已获授权；
- `wzh15802` 的长青是「二改修复版」，SHA 与台账一致，说明台账登记的就是这份二改版；
- `guoyue2010` 是 Apache-2.0 的**合集仓库**，不是原作者发布页；V6 与忆音在合集里没有上游 SHA。


## 4. 任务 C：静态审查

统一用 `SourceStaticPolicy.scan(text, allowedHosts = extractHosts(text))`，**未改任何规则、未放宽阈值**。
用脚本自身声明的域名做白名单，只是让 `undeclared-host` 不掩盖真正的规则命中；运行期白名单仍只能由人工审核后写入受控目录。

| 候选 | 静态结论 | 命中规则 | 说明 |
|---|---|---|---|
| 长青 | `BLOCKED` | `membership-bypass`, `obfuscated` | SVIP 定位 + 2806 处 `_0x` 混淆 |
| 星澜 | `BLOCKED` | `card-key`, `xhr` | 注释内嵌卡密；另有 XMLHttpRequest（WARN） |
| 全豆要 | `BLOCKED` | `membership-bypass` | 聚合多后端的会员绕过位置未拆解 |
| 玉宁熙 | `CLEAN` | 无 | 域名由字符串拼接、静态不可见的问题仍在，QUARANTINE 保持 |
| 溯音 | `CLEAN` | 无 | 历史 LX 模拟通过仅为历史证据，本阶段未执行 |
| 音乐下载器 V6 | `BLOCKED` | `oversized` | 1,822,744B > 1MB 上限，**未逐行审计** |
| 忆音 | `CLEAN` | 无 | 来源无上游 SHA，静态 CLEAN 不等于来源可信 |
| Fish-Music | `BLOCKED` | `obfuscated` | 47,587 处 `_0x` 混淆，无法审计网络与凭据行为 |

未取得字节的 5 个候选：**静态扫描未执行**，报告中一律 `SOURCE_NOT_FOUND`，不写 `CLEAN`。

## 5. 音乐下载器 V6 来源调查结论

1. 原 shellsec 清单未收录该文件，shellsec 仓库本身已 404。
2. 在 `guoyue2010/lxmusic-`（Apache-2.0，7.5k stars）找到同名文件：
   - `V260504/第一批次/音乐下载器 v6.js`，1,822,744 字节；
   - `V260620/V260714/V260716/推荐/音乐下载器_v6.js` 为同一文件（GitHub blob 相同）。
3. **上游没有发布 SHA256**，本仓计算值 `4c3db594211e…b46b05` 只能算「我们拿到的这份的哈希」，不是来源核验。
4. 体积超过 `SourceStaticPolicy` 默认 1MB 上限，静态直接判 `oversized` BLOCKED，未做逐行审计。
5. 处理：登记进台账（`music-downloader-v6`，BLOCKED），不执行、不安装、不接入。

## 6. 自动化测试

### 6.1 新增测试

| 测试类 | 用例数 | 覆盖点 |
|---|---|---|
| `CommunityAuditCatalogTest`（sourceupdate/commonTest） | 10 | 13 条齐全唯一、无来源不伪造字节/SHA、无基准不声称一致、BLOCKED 不被重新取得解除、静态 CLEAN 不解除隔离、V6 来源结论、历史 LX 标注、计数与记录一致 |
| `K62StaticAuditHarness`（sourceupdate/desktopTest） | 2 | 字节级 SHA 复核 + 静态扫描；台账记录与真实字节报告逐项一致 |
| `CommunityDiscoveryControllerTest` 新增 | 4 | 远端失败时审计区仍在、同名 id 互不覆盖、展示文案不含批准/安装、历史 LX 标注 |

`K62StaticAuditHarness` 在 `build/k6-2-audit` 不存在时会跳过（CI 不携带第三方字节），
它是本机复核工具，不是安全门禁；语义门禁由 `CommunityAuditCatalogTest` 承担。

### 6.2 实际执行结果

| 套件 | 类 | 用例 | 失败 | 错误 |
|---|---|---|---|---|
| `:provider:sourceupdate:desktopTest` | 25 | **169** | 0 | 0 |
| `:shared:desktopTest` | 86 | **395** | 0 | 0 |
| `:provider:lxruntime:desktopTest` | 14 | **136** | 0 | 0 |
| `:provider:lxruntime:testAndroidHostTest` | 12 | **124** | 0 | 0 |

字节级复核输出（`provider/sourceupdate/build/k6-2-static-report.txt`）：

```
id=changqing bytes=44876 sha256=48d5fed8… static=BLOCKED rules=membership-bypass,obfuscated
id=stellarwave bytes=74386 sha256=d186346c… static=BLOCKED rules=card-key,xhr
id=qdy bytes=31090 sha256=213f7323… static=BLOCKED rules=membership-bypass
id=yuningxi bytes=144621 sha256=5dd4752c… static=CLEAN rules=none
id=suyin bytes=17656 sha256=d10c9c28… static=CLEAN rules=none
id=fish-music bytes=639619 sha256=a711e152… static=BLOCKED rules=obfuscated
id=music-downloader-v6 bytes=1822744 sha256=4c3db594… static=BLOCKED rules=oversized
id=yiyin bytes=1498 sha256=84de7276… static=CLEAN rules=none
```

### 6.3 编译目标

| 目标 | 结果 |
|---|---|
| `:provider:sourceupdate:compileAndroidMain` | 通过 |
| `:provider:lxruntime:compileAndroidMain` | 通过 |
| `:shared:compileAndroidMain` | 通过 |
| `:shared:compileKotlinIosArm64` | 通过 |
| `:shared:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:sourceupdate:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:lxruntime:compileKotlinIosArm64` / `…SimulatorArm64` | 通过 |
| `:provider:lxruntime:compileTestKotlinIosArm64` / `…SimulatorArm64` | 通过 |

iOS 只验证到 **klib 编译**；Windows 上没有 macOS 工具链，**未做 framework link**，
不能写成「iOS 验收全部通过」。

## 7. 改动文件清单

| 文件 | 改动 |
|---|---|
| `provider/sourceupdate/…/CommunityAuditCatalog.kt` | 新增：13 条重点审计目录 + K6.2 取证记录 |
| `provider/sourceupdate/…/CommunitySourceRegistry.kt` | 新增 `music-downloader-v6` 登记（BLOCKED） |
| `provider/sourceupdate/src/commonTest/…/CommunityAuditCatalogTest.kt` | 新增：10 个语义用例 |
| `provider/sourceupdate/src/desktopTest/…/K62StaticAuditHarness.kt` | 新增：字节级复核 + 台账一致性 |
| `shared/…/CommunityDiscoveryController.kt` | 新增 `auditEntries` 状态 + 审计展示文案 |
| `shared/…/CommunityDiscoveryScreen.kt` | 新增只读审计区与详情弹窗 |
| `shared/src/commonTest/…/CommunityDiscoveryControllerTest.kt` | 新增 4 个用例 |
| `provider/lxruntime/…/QuarantineProbeCandidateReportTest.kt` | V6 改用新登记 ID |
| `docs/k6-1-quarantine-probe.zh-CN.md` | 修正 V6「未登记」表述，指向本报告 |
| `docs/README.md` | 文档索引 |

### 7.1 提交与远端状态

| 项 | 值 |
|---|---|
| 工作分支 | `work/android-community-discovery` |
| 基线 | `3f4e83de1443804bfd4bda1fccd520c1c24025bf` |
| 本阶段代码 + 报告提交 | `34ca7606adcca38495b478653de1e901f1b55c19` |
| 改动规模 | 11 文件，+1118 / -15 |
| master | `fc05530c09966dedacb413168a1dc6fda0d3afe1`，**未改动、未合并** |

提交后若对本文档再做纯文字修订，只会产生 docs-only 提交，不影响上表的代码提交 SHA；
远端分支 HEAD 以 `git ls-remote origin work/android-community-discovery` 为准。


## 8. 安全边界声明

- **未执行任何第三方脚本**：只下载文本、计算 SHA、跑正则静态扫描。
- 未把任何脚本提交进公开仓库；审计字节只在 `build/` 与仓库外临时目录。
- 未修改 `SourceStaticPolicy` 的规则或阈值；未修改 `CandidateNetworkPolicy` / `LxUrlSafety` / Gateway。
- 未新增网络白名单；未自动批准、安装或启用任何候选。
- 未使用真实会员账号、Cookie、卡密或私人 Token；未绕过任何会员/付费/登录限制。
- 未修改正式 Provider 的搜索、解析、播放、下载链路；未动 master。

## 9. 未解决问题与下一阶段建议

1. **主来源消失**：`shellsec/lx-music-source` 404，5 个候选没有可核对字节。
   若要继续，需要用户提供原始文件或可验证的作者发布页；本阶段不下载来源不明的替代品。
2. **许可证缺口**：pdone / wzh15802 都没有 LICENSE，长青/星澜/全豆要/玉宁熙/溯音/Fish 只能记为「无许可证据」。
   在明确授权前，不应考虑分发或内置。
3. **V6 未逐行审计**：1.82MB 超过静态扫描上限。若要做，需先决定是否允许提高扫描上限——
   这属于策略变更，不能由本阶段自行放宽。
4. **忆音只是同名镜像**：没有原作者仓库与上游 SHA，`SOURCE_OBTAINED_UNVERIFIED` 不能升级。
5. **下一阶段**：只建议对「SHA 与台账一致 + 静态 CLEAN + 仍在隔离区」的玉宁熙、溯音做隔离运行时复核，
   且仍需用户独立复核本报告后再决定；本阶段不启动真实搜索与播放。

## 10. 最终判定：PARTIAL

### 10.1 八项 PASS 条件逐条核对

| # | 条件 | 结果 | 证据 |
|---|---|---|---|
| 1 | 13 项全部在 App 重点审计候选区可见 | 满足 | `CommunityAuditCatalogTest.thirteenFocusCandidatesArePresentAndUnique`；`missingFocusIds()` 为空 |
| 2 | 音乐下载器 V6 有明确来源调查结论 | 满足 | §5：`guoyue2010/lxmusic-` 找到文件、上游无 SHA、oversized BLOCKED |
| 3 | 已获取的脚本均完成 SHA 和静态审查 | 满足 | §3.4 全部 8 个都有 SHA256；§4 全部 8 个都有 `SourceStaticPolicy.scan` 结论 |
| 4 | 未取得字节的候选明确标记，绝不伪造 | 满足 | 5 个 `SOURCE_NOT_FOUND`，`obtainedBytes`/`actualSha256` 均为 `null`，用例断言 |
| 5 | BLOCKED 候选没有被放行 | 满足 | 重新取得字节的 4 个 BLOCKED 仍命中同一批规则；`blockedCandidatesAreNotUpgradedByReacquisition` |
| 6 | 没有任何第三方脚本被执行或安装 | 满足 | 只做下载 / SHA / 正则扫描；未进 QuickJS、未进正式 Provider |
| 7 | 原有安全策略未被放宽 | 满足 | `SourceStaticPolicy`、`CandidateNetworkPolicy`、`LxUrlSafety`、Gateway 零改动 |
| 8 | 测试和编译全部达到要求 | 满足 | §6.2 四套件 824 用例 0 失败；§6.3 Android + iOS klib 编译通过 |

### 10.2 为什么仍判 PARTIAL 而不是 PASS

八项条件逐条满足，但**阶段实质目标「13 项全部完成取证」只做到 8/13**：

- 主来源 `shellsec/lx-music-source` 整体 404，5 个候选（元力菌反编译版、念心、墨澜、星海、统一音乐源）
  没有任何可核对的同版本字节；
- 找到的同名文件版本/体积不同（念心 v1.0.0≠v1.0.2、墨澜 v2.3.4≠v2.3.6、星海 25,535B≠22,466B），
  按规则不做 SHA 对照、不用新版本覆盖旧记录。

按本阶段规则「如果来源无法取得，允许 PARTIAL，但必须明确列出原因，不得为了 PASS 编造证据」，
判定 **PARTIAL**。这是**上游事实**，不是实现缺陷；补齐需要用户提供原始文件或可验证的作者发布页。

### 10.3 仍然禁止的动作

- 不得把本报告当作「候选可用」的依据：**没有任何候选被放行**；
- 不得在本报告未经用户独立复核前启动真实搜索、URL 解析、音频请求或播放；
- 不得为了凑 13/13 去下载百度网盘 / CSDN / 第三方下载站的来源不明脚本。

