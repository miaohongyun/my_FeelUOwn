# K6.20 最终验收报告

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；基线 `69fd691f996c3a7ed6de705f300729595d657760`（K6.19）；master `fc05530c09966dedacb413168a1dc6fda0d3afe1` 未动。
- 唯一评价标准：**普通中国用户能否更容易找到想听的中文歌曲，并真正、稳定地听到完整歌曲**。
- 相关报告：`k6-20-overview`、`k6-20-existing-upstream-stability`、`k6-20-lx-source-audit`、`k6-20-musicfree-plugin-audit`、`k6-20-public-catalog-audit`、`k6-20-independent-upstream-inventory`、`k6-20-chinese-coverage`、`k6-20-playback-reliability`、`k6-20-official-platform-fallback`、`k6-20-quality-evidence`、`k6-20-security-review`；证据 `docs/evidence/k6-20/`（含 `manifest.json`）。

## 1. 工程验收：GO

| 验收项（I 阶段） | 结果 | 依据 |
|---|---|---|
| 新来源适配器符合架构、仅注册不默认启用 | PASS | `provider/publicweb` 4 后端 / 3 `upstreamKey`，`ProviderComposition` 末尾注册、非默认启用/顺序，`K620PublicWebRegistrationTest` |
| 统一调度与回退正常 | PASS | 7 态健康机、429 `Retry-After` 冷却、half-open 探测、用户关闭永不复活、`upstreamKey` 去重、11 类失败分类，`AggregateSchedulerTest` + `PublicWebProviderTest` |
| 自动化测试通过且新增测试实际执行 | PASS | 618 套件 / 3717 用例 0 失败/错误/跳过（当前 XML 620/3720）；新增 `PublicWebProviderTest`、`K620PublicWebRegistrationTest`、`AggregateSchedulerTest` +5、`OfficialPlatformLinksTest` +3 均实际执行。定向强制重跑曾出现 1 次既有 `K66CommunitySearchToPlaybackFlowTest` 并发 flaky 失败，单独重跑与完整 `:shared:desktopTest --rerun` 均通过，与 K6.20 改动无关；详见 `automated-regression-summary.txt` 第 7 节 |
| 用户设置无回归 | PASS | `ciArchitectureCheck`、`ciAndroidTest`、能力注册表保守声明 |
| 安全策略不放宽 | PASS | `security-audit.json` PASS；未改 Manifest/network_security_config；无内嵌凭据/日志泄漏；证据脱敏 0 敏感命中 |
| 官方平台跳转若实施则有完整测试 | PASS | `OfficialPlatformLinksTest` +3、`UnifiedCatalogSearchAdapterTest`；仅用户点击、不自动跳转、不计入播放成功 |
| 跨目标编译与构建 | PASS | `assembleDebug` / `assembleRelease`（签名校验通过）、Lint 0 error/42 warning、Desktop/Android/iOS 编译通过 |

## 2. 曲库验收：PARTIAL

| 努力目标（不得降低标准达成） | 实测 | 是否达成 |
|---|---|---|
| 严格身份命中率 ≥85% | **179/200 = 89.5%** | 达成 |
| 完整音频流验证 ≥70% | **176/200 = 88.0%**（STREAM_VERIFIED 且非试听） | 达成 |
| 至少 3 个独立符合条件播放上游 | 可实际取流 5 个（新增 3 个），但 **A 类 = 0**（均无公开条款），默认启用 0 | **未达成** |
| 明显增加现代中文流行真实可播放数量 | K6.19 严格口径 0 → **52/54 = 96.3%**；E1 固定样本新增 34 首 | 达成 |
| 两条以上线路有效回退 | **170/200 = 85.0%** ≥2 条独立完整线路（153 首 ≥3 条） | 达成 |
| 真实可核实高音质/无损 | 单样本 `LOSSLESS_VERIFIED`（vkeys q10，不可复现）；批量 0；稳定无损来源 0 | **未达成** |

**曲库判定 PARTIAL**：覆盖、完整播放、多线路回退、现代中文流行均有实质提升，且 K6.19 原始 112 条未改分母、原 57 首可播 0 首丢失；但「至少 3 个符合使用条件（A 类）的独立上游」与「稳定可验证无损」未达成，新增来源全部不默认启用。不通过修改分母、删除失败样本或改变成功定义制造进步。

## 3. 整体产品验收：NO-GO

整体产品 GO 的必要条件：**普通用户无需技术配置即可稳定搜索并播放足够多中文歌曲，且核心体验经真实验证**。当前不满足：

1. **默认体验未改变**：新增 3 个上游均为无公开条款的 B 类来源，按 B5「无法确认授权/使用条件的来源不能进入生产启用名单」不默认启用；默认开启的 19 个既有来源中现代中文流行真实可播放仍为 0（K6.19 结论延续）。普通用户需手动开启「公开网络音源（合规聚合）」才能使用新增能力。
2. **无 A 类合规上游**：5 个可用上游全部为 `ThirdPartyPublicUnverified`，原有两个上游稳定性未改善（gdstudio 429 22.6%、vkeys 风控 53.6%）。
3. **核心体验未经真机/中国大陆网络验证**：Android 真机出声与大陆网络为 NOT_RUN（K6.18/K6.19 BLOCKED 延续），本机为桌面经代理出网，不能冒充真机听音。

## 4. 最终判断必答 7 问

1. **与 K6.19 相比普通用户能多听多少首中文歌曲？**
   能力层面：K6.19 固定 112 首中 **+34 首**完整可播（57 → 91，81.25%），200 条合计 176 首完整可播、现代中文流行 52/54。**但新增来源不默认启用**，默认设置的普通用户当前多听 **0 首**；需手动开启来源开关方可获得这 34 首新增能力。
2. **是否真正新增独立播放上游？**
   是：新增 3 个可实际取流的独立 API 运营方（`xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`），按 `upstreamKey` 去重合计 5 个；其中 `xinghai-kxwa`（`service=unified`）独立性存疑，严格口径新增独立 2 个。全部为 B 类（无公开条款），A 类 0。
3. **原有两个上游稳定性是否改善？**
   没有。gdstudio 164 次尝试 37 次 429（22.6%），批量场景仍不可用；vkeys 237 次尝试 127 次 `110001` 风控（53.6%，高于 K6.19 的 34 条）。改善来自新增上游与多线路回退，而非原上游变稳。
4. **搜索到但无法播放的歌曲是否减少？**
   是。严格身份命中 179 首中仅 **3 首**无法完整播放（E1-085 仅试听片段、E2-024、E2-056），命中→完整播放转化 176/179 = 98.3%（K6.19 为 57/92 = 62.0%）；另有 21 首无严格身份命中，走官方搜索/跳转兜底。
5. **同一首歌是否有更多可靠回退线路？**
   是。170/200（85.0%）具备 ≥2 条独立完整线路，153 首 ≥3 条；K6.19 原 57 首全部 vkeys 单线，现其中 56 首新增第二条线路。实测 107/109 首出现上游失败的歌曲最终完整可播。
6. **是否找到真正可验证的无损中文来源？**
   **没有稳定可用的无损来源。** 仅找到 1 个单样本 `LOSSLESS_VERIFIED`（vkeys `quality=10` 平凡之路，FLAC 24bit/48kHz，63,971,339 字节，全流解码 rc=0，22–23kHz 有真实能量排除有损转码），但同曲 `quality=9` 风控、不可稳定复现；bileizhen 16bit/44.1kHz FLAC 仅 `DECODE_VERIFIED`；批量 200 条无损 0。应用对无证据线路按普通/未知音质显示，不宣传无损。
7. **用户是否可不配置任何技术参数使用这些能力？**
   **否。** 新增来源按 B 类不默认启用；用户无需导入脚本、无需填写第三方 API 地址，但需在来源设置中手动开启来源开关。默认 19 个来源的现代中文流行真实可播放仍为 0。

## 5. 解除 NO-GO 条件

1. 获得**公开使用条件明确（A 类）**的合法中文曲库或正规开放授权来源，并默认启用，使普通用户零配置即可稳定播放足够多中文现代流行；
2. 在具备 Android 真机、中国大陆手机网络与合法测试素材的环境补跑 K6.18/K6.19/K6.20 真机用例并逐项回填证据；
3. 获得可稳定复现的真实无损 provenance 来源与证据。

## 6. 边界声明

- 桌面真实网络实测（经本地代理出网，非中国大陆直连、非 Android 真机出声），不把桌面流/解码证据冒充真机听音。
- 不绕过会员/付费/登录/DRM/卡密；不执行/移植历史 BLOCKED 脚本；不复制脚本内嵌秘密；不把试听当完整；不把 B 类写成 A 类；不把官方跳转计入播放成功；不为宣传无损降低标准。
- K6.18/K6.19 报告与证据未回写、未修改；master 未合并/未推送。
