# K6.20 总览：中文音乐公开来源扩展、播放稳定性提升与用户无配置体验专项

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；基线 HEAD `69fd691f996c3a7ed6de705f300729595d657760`（K6.19）；master `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未改动、未合并、未推送。
- 唯一评价标准：**普通中国用户能否更容易找到想听的中文歌曲，并真正、稳定地听到完整歌曲**。不以新增 Provider/脚本数量、HTTP 200、接口返回或播放器状态冒充真实可播放。
- 一句话结论：**工程 GO；曲库 PARTIAL；整体产品 NO-GO。** 实测覆盖与回退大幅提升（200 条严格身份命中 89.5%、完整可播放 88.0%、现代中文流行 96.3%、多线路 85.0%），但新增 3 个上游均为无公开条款的 B 类来源（A 类 0 个、默认启用 0 个），普通用户默认体验未改变，且无真机/中国大陆网络出声验证。

## 1. 交付物

### 1.1 代码

| 模块 | 内容 |
|---|---|
| `provider/publicweb`（新增） | `PublicWebProvider` / `PublicWebBackends`：4 个合规启用后端（`xunhuisi-qq`、`bileizhen-wy`、`xinghai-wy`、`xinghai-kg`），3 个独立 `upstreamKey`（`xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`）；其余候选全部隔离（需凭据/内嵌秘密/不可达/返回 HTML/重复上游） |
| `provider/runtime` | 聚合调度器：7 态健康机（含 `RateLimited`、`Disabled`）、429 冷却与 `Retry-After`、half-open 低频探测、用户关闭来源永不复活、`upstreamKey` 去重（同上游只试一次）、11 类播放失败分类与用户文案；`AggregateUrlPolicy` 新增 `fsandroid.tx.kugou.com` 明文音频升级白名单 |
| `core/model` | `OfficialPlatformLinks` 扩展 9 个平台官方搜索页/公开分享页/兜底链接/主机白名单/ID 校验；`CatalogPresentation` 不可播卡片生成 `officialFallbackUrl`，状态文案改为「暂时没有可用播放来源」 |
| `shared` | 注册 `publicweb-aggregate`（仅注册、非默认启用、非默认顺序、能力保守声明）；搜索结果不可播时显示「在官方音乐平台打开」按钮（仅用户点击，不自动跳转、不计入播放成功） |
| 测试 | 新增 `AggregateSchedulerTest` +5、`OfficialPlatformLinksTest` +3、`PublicWebProviderTest` 8、`K620PublicWebRegistrationTest` 4（后两者在 desktop + androidHost 各执行一次，净增 +2 套件 / +29 用例） |
| 脚本 | `scripts/k6-20-write-manifest.py` |

### 1.2 报告（13 份 `docs/k6-20-*.zh-CN.md`）

| 报告 | 内容 |
|---|---|
| `k6-20-overview`（本文件） | 总览与最终结论 |
| `k6-20-existing-upstream-stability` | A：gdstudio / vkeys 重审与四选一结论；A3 健康状态实现 |
| `k6-20-lx-source-audit` | B1：LX Music 18 个脚本静态审计与候选探测 |
| `k6-20-musicfree-plugin-audit` | B2：MusicFree 13 个插件审计 |
| `k6-20-public-catalog-audit` | B3/B4/B5：公开音乐目录、Bilibili 边界、候选加权评分 |
| `k6-20-independent-upstream-inventory` | C1/C2/C3：上游身份、去重、数量口径、A–E 分层 |
| `k6-20-chinese-coverage` | D：200 条中文测试集覆盖、与 K6.19 逐条对比、D4 六问 |
| `k6-20-playback-reliability` | E：统一路由、失败分类、稳定性实测、成功定义 |
| `k6-20-official-platform-fallback` | F：官方平台兜底体验与统计口径 |
| `k6-20-quality-evidence` | G：格式/码率/解码/频谱与无损判定 |
| `k6-20-security-review` | H/I3：安全与合规审计 |
| `k6-20-final-acceptance` | 最终验收判定与 7 问回答 |
| 证据目录 | `docs/evidence/k6-20/`（18 个脱敏文件 + `manifest.json`） |

### 1.3 关键证据文件

`chinese-query-set-200.csv`（200 条测试集）、`coverage-cases.csv`/`coverage-cases.json`（逐曲逐线路）、`coverage-summary.json`、`failed-samples.json`、`quality-evidence.json`、`lx-static-audit.json`、`musicfree-plugin-inventory.json`、`candidate-probe.json`、`candidate-probe-extra.json`、`upstream-probe-a.json`、`upstream-probe-vkeys-q10.json`、`public-catalog-probe.json`、`supplemental-m7m8-probe.json`、`upstream-inventory.json`、`upstream-versions.json`、`security-audit.json`、`automated-regression.log`、`automated-regression-summary.txt`、`android-lint.log`、`android-lint-report.txt`、`build-report.txt`、`manifest.json`。

## 2. 核心结果（实测数字）

### 2.1 200 条中文测试集（桌面真实网络，经代理出网）

| 指标 | K6.19（112 条） | K6.20（200 条） | K6.20 E1 子集（112 条，同 K6.19 样本） |
|---|---|---|---|
| 搜索请求成功 | 112/112 | 200/200（100%） | 112/112 |
| 严格身份命中 | 92/112（82.1%） | **179/200（89.5%）** | 92/112（82.1%，一致） |
| 完整可播放 | 57/112（50.9%） | **176/200（88.0%）** | **91/112（81.25%）** |
| 现代中文流行完整可播 | 0（严格口径） | **52/54（96.3%）** | — |
| ≥2 条独立完整线路 | 0 | **170/200（85.0%）** | 88/112 |
| 有效独立播放上游 | 2 | **5**（+3） | 5 |
| 新增可播（对比 K6.19 基线） | — | — | **+34 首，丢失 0 首** |
| 严格命中但不可完整播放 | 35/92 | **3/179**（E1-085 试听片段、E2-024、E2-056） | 1/92 |

- 逐类与逐曲明细、D4 六问完整回答见 `k6-20-chinese-coverage.zh-CN.md`。
- 测试集：E1-001..E1-112 为 K6.19 原始样本原样保留；E2-001..E2-088 为新增 88 条（近年华语流行、近年中文网络流行、粤语/方言/民族、女歌手、男歌手、组合乐队、经典华语）。

### 2.2 上游结论

| upstreamKey | 分层 | 结论 | 实测表现（200 条批量） |
|---|---|---|---|
| `gdstudio-api-php` | B 类 | **仅限低频使用（批量场景熔断）** | 164 次尝试 37 次 429（22.6%），成功 111（67.7%） |
| `vkeys-api` | B 类 | **仅限低频使用** | 237 次尝试 127 次 `110001` 风控（53.6%），成功 93（39.2%） |
| `xunhuisi-store`（新） | B 类 | 注册不默认启用 | 178 次尝试成功 173（97.2%）；m4a 实测约 192k AAC（上游标签 320k 不实，应用已按 192k 声明） |
| `bileizhen-top`（新） | B 类 | 注册不默认启用 | 166 次尝试成功 144（86.7%）；其余 21 次为探测脚本 m7/m8 白名单误拒；16/44.1 FLAC 完整解码通过（DECODE_VERIFIED） |
| `xinghai-kxwa`（新，独立性存疑） | B 类 | 注册不默认启用 | 312 次尝试成功 289（92.6%）；wy 320k 兑现良好；kg 29% 线路实际约 128k 或片段 |

- **A 类（公开条件明确、稳定可用）上游：0 个；默认启用：0 个。** 新增 3 个可实际取流的独立 API 运营方（严格口径新增独立 2 个 + xinghai 独立性存疑），但均无公开条款，不满足「符合使用条件」，不为了凑数字把 B 类写成 A 类。
- 原有两个上游稳定性**未改善**；改善来自新增上游与多线路回退。

### 2.3 质量与无损

- 批量 809 条成功线路全部 `STREAM_VERIFIED`；完整线路 784 条、试听/片段 25 条（21 首涉及，仅 E1-085 完全依赖片段）。
- 声明偏差：xunhuisi 标签 320k 实测 192k（已改保守声明）；xinghai kg 30 条完整线路实际约 128k、13 条片段；bileizhen/gdstudio 各 2 条片段。
- 固定样本：gdstudio 320k mp3、vkeys q8 320k mp3、bileizhen 16/44.1 FLAC、vkeys q10 24/48 FLAC、xunhuisi m4a 均 `DECODE_VERIFIED`；**vkeys q10 24bit/48kHz FLAC 单样本达到 `LOSSLESS_VERIFIED`**（频谱 22–23kHz 有真实能量，排除有损转码），但同曲 quality=9 风控、不可稳定复现 → **无稳定可用的无损来源**。

### 2.4 官方平台兜底

- 9 个平台官方搜索页/公开分享页；不可播卡片显示「在官方音乐平台打开」，仅用户点击触发，不自动跳转、不伪装 App 内播放、不计入播放成功率。
- 200 条中 24 首不可完整播放全部可走官方兜底（3 首可生成平台分享页；21 首无严格身份命中不生成伪造卡片）。
- 未做真机点击打开验证；无严格身份命中的查询暂未在界面提供全局「去官方平台搜索」入口（API 已具备，列为后续项）。

### 2.5 安全与工程

- 安全审计 PASS：未改动 Manifest/network_security_config/keystore；新增代码无 `http://` 字面量、无日志调用、无 TLS 放宽、无内嵌凭据；302 手动校验、响应体 512KB 有界读取、8s 超时；证据目录脱敏扫描 0 命中（播放 URL 仅留主机名，移除 IP/device/auth/响应正文，脚本作者群链接已脱敏）。
- 自动化与构建：见 `k6-20-final-acceptance.zh-CN.md` 与 `docs/evidence/k6-20/automated-regression-summary.txt`、`build-report.txt`。

## 3. 最终判断（必答 7 问）

1. **与 K6.19 相比普通用户能多听多少首中文歌曲？**
   能力上：固定 E1 112 首中新增 **34 首**完整可播（57 → 91）；200 条整体 176 首完整可播。**但新增来源均不默认启用**，普通用户不改设置时默认体验未增加；需在来源设置中手动开启「公开网络音源（合规聚合）」才能获得这些新增歌曲。
2. **是否真正新增独立播放上游？**
   是：新增 3 个可实际取流的独立 API 运营方（`xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`），按 `upstreamKey` 去重合计 5 个；其中 xinghai 独立性存疑（`service=unified` 转发层），严格口径新增独立上游 2 个。全部为 B 类（无公开条款）。
3. **原有两个上游稳定性是否改善？**
   没有。gdstudio 429 比例 22.6%，vkeys 风控 53.6%（高于 K6.19）；改善来自新增上游与多线路回退。
4. **搜索到但无法播放的歌曲是否减少？**
   是。严格身份命中 179 首中仅 3 首无法完整播放（命中→完整播放转化 176/179 = 98.3%；K6.19 为 57/92 = 62.0%）；另有 21 首无严格身份命中，走官方搜索/跳转兜底。
5. **同一首歌是否有更多可靠回退线路？**
   是。170/200 首（85.0%）具备 ≥2 条独立完整线路，153 首（76.5%）≥3 条；K6.19 原 57 首可播歌曲全部为 vkeys 单线，现在 56 首获得第二条线路。实测中 107/109 首出现上游失败的歌曲最终完整可播。
6. **是否找到真正可验证的无损中文来源？**
   技术上找到 1 个单样本 `LOSSLESS_VERIFIED`（vkeys quality=10，FLAC 24bit/48kHz，63,971,339 字节，全流解码通过，22–23kHz 有真实能量）；但不可稳定复现（同曲 quality=9 风控），bileizhen 16/44.1 FLAC 仅 `DECODE_VERIFIED`，批量 0 无损 → **没有稳定可用的无损来源**。
7. **用户是否可不配置任何技术参数使用这些能力？**
   **否。** 新增来源为 B 类条款未核实来源，按边界不默认启用；用户无需导入脚本、无需填写 API 地址，但需在来源设置中手动开启来源开关才能使用。默认开启的 19 个既有来源中现代中文流行真实可播放仍为 0（K6.19 结论延续）。

## 4. 判定

| 维度 | 判定 | 依据 |
|---|---|---|
| 工程（新增来源合规架构、调度与回退、测试、设置无回归、安全不放宽、官方跳转完整测试） | **GO** | 见 `k6-20-final-acceptance` 第 1 节 |
| 曲库（200 条严格命中率、完整流比例、新增可播、现代中文流行、独立上游、多线路、高音质） | **PARTIAL** | 命中率 89.5% ≥85%、完整流 88.0% ≥70%、新增可播 +34、现代流行 96.3%、多线路 85.0% 均达成；但「至少 3 个符合使用条件（A 类）独立上游」未达成（A 类 0），稳定无损来源 0，默认启用 0 |
| 整体产品（普通用户无需技术配置即可稳定搜索并播放足够多中文歌曲，核心体验经真实验证） | **NO-GO** | 新增来源均不默认启用，普通用户默认体验未改变；无 A 类合规上游；Android 真机出声与中国大陆网络验证 NOT_RUN（K6.18/K6.19 延续） |

**解除 NO-GO 需要**：① 找到公开使用条件明确（A 类）的合法中文曲库/授权来源并默认启用；② 真机 + 中国大陆网络 + 合法测试素材补跑真机出声与网络验收；③ 稳定的无损 provenance 证据来源。

## 5. 边界声明

- 本阶段实测为桌面真实网络（经本地代理出网，非中国大陆直连、非 Android 真机出声验收）；不把桌面解码/流证据冒充真机听音。
- 不绕过会员/付费/登录/DRM/卡密；不执行/移植历史 BLOCKED 脚本；不复制脚本内嵌秘密；不把试听当完整；不把 B 类来源写成 A 类；不把官方跳转计入播放成功；不为宣传无损降低证据标准。
- K6.18/K6.19 报告与证据未回写、未修改。
