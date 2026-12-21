# K6.13 最终验收报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`
> 基线 HEAD：`a33fef49fa4c07e035cb9a501c0faa04de5f1265`
> master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未修改）
> 阶段性质：曲库基础架构原型开发、官方合作接入验证、原创授权曲库样板建设

## 1. 最终决策

### 总体决策：**PARTIAL**

- **工程状态：GO（通过）**——统一曲库核心模型、录音身份、来源能力声明、音质证据、跨来源搜索合并、统一播放路由原型、本地曲库增强、官方外链入口、原创授权曲库导入工具均已完成并通过自动化测试；全量测试 3,453 次执行 0 失败，Android Debug APK 构建通过，iOS klib 编译通过。架构与既有模型兼容，未破坏 `TrackLicense`、默认 Provider 集合、设置迁移与全关语义。
- **商业曲库状态：PARTIAL（未取得）**——QQ 音乐、酷狗、网易云、咪咕均处于 `APPLICATION_PREPARED`，未实际提交、无回执、无官方 SDK/沙盒/合作；原创授权样板曲目 **0 首**，10 位优先作者均未联系。
- 依据任务书第十七节：“架构原型完成，但官方合作或原创授权仍未取得”即 **PARTIAL**。工程基础能力可以继续推进，外部合作任务保留。

## 2. 工程验收对照

| 验收项 | 结果 | 证据 |
|---|---|---|
| 新增统一曲库模型 | 通过 | `CatalogModels.kt`、`CatalogModelsTest`、`k6-13-canonical-track-model.zh-CN.md` |
| 新增录音身份模型 | 通过 | `RecordingIdentity.kt`、`RecordingIdentityMatcherTest`（50 样本）、`k6-13-recording-identity.zh-CN.md` |
| 新增来源能力声明 | 通过 | `SourceCapabilityDeclaration`、`SourceCapabilityRegistry.kt`、保守默认声明测试 |
| 新增音质证据 | 通过 | `QualityEvidence.kt`、`AudioFileQualityParser.kt`、`QualityEvidenceSamplesTest`（20 样本）、`k6-13-quality-evidence.zh-CN.md` |
| 完成跨来源搜索合并 | 通过 | `CatalogSearchMerger.kt`、`CatalogSearchMergerTest`（100 样本）、`UnifiedCatalogSearchService`、`k6-13-search-merge.zh-CN.md` |
| 完成播放路由原型 | 通过（原型） | `UnifiedPlaybackRouter.kt`、`UnifiedPlaybackRouterTest`（30+30 样本）、`k6-13-playback-router.zh-CN.md` |
| 完成本地音质与去重增强 | 通过（模型/工具级） | `LocalLibraryModels.kt`、`LocalLibraryEnhancement.kt`、`LocalAudioFileInspector.kt`、`k6-13-local-library-enhancement.zh-CN.md` |
| 完成官方跳转入口原型 | 通过 | `OfficialPlatformLinks.kt`、`OfficialPlatformLinksTest` |
| 完成原创曲库导入工具 | 通过（工具级） | `AuthorizedCatalogModels.kt`、`AuthorizedCatalogImporter.kt`、`AuthorizedCatalogImporterTest`、`k6-13-original-catalog-import.zh-CN.md` |
| 现有平台编译通过 | 通过（桌面运行时/桌面 App 模块受本机 JDK 25 缺失限制） | `test-logs/all-tests.log`、`android-debug-build.log`、`ios-compile.log`、`desktop-runtime-compile.log` |
| 现有测试无回归 | 通过 | 全量 3,453 次执行 0 失败/错误/跳过 |
| 新增测试全部通过 | 通过 | K6.13 新增 78 个唯一测试方法全部通过 |

## 3. 产品验收对照

| 验收项 | 结果 | 说明 |
|---|---|---|
| 1. 同一录音多来源正确合并 | 通过（单元/集成） | 100 个合并样本 + 统一搜索服务集成测试；FLAC/MP3 同录音合并并按证据优先 |
| 2. 翻唱和原唱不被错误合并 | 通过 | 版本冲突直接判 `DIFFERENT_RECORDING`；同名不同艺术家不合并 |
| 3. 现场版和录音室版可区分 | 通过 | `RecordingVersion` + 版本选项；Live/Studio 独立卡片 |
| 4. 不完整试听不显示为完整歌曲 | 通过 | `isPreview` 来源不可播放，文案“仅试听，不是完整歌曲” |
| 5. 未授权音源不进入播放候选 | 通过 | `RightsPermissionStatus` 未知不升级；合并与路由双重过滤；下载仍受 `evaluateDownloadPermission` 门禁 |
| 6. 音质排序有实际证据 | 通过 | `QualityEvidence` 档位 + `qualitySortScore`；扩展名/容器头不等于母带无损 |
| 7. 播放失败能合理回退 | 通过（原型） | 路由原型 30 个失败回退样本；**尚未接入实际播放器执行链** |
| 8. 本地音乐与在线歌曲建立关联 | 部分 | `LocalOnlineMatcher` 与统一搜索服务已实现并测试；**Android/iOS/Desktop 现有扫描器尚未写入音质/SHA-256** |
| 9. 普通用户无需管理 Provider | 部分 | 统一卡片默认隐藏 Provider 名称；**现有 Compose 搜索结果页面尚未切换到统一卡片** |
| 10. 未获授权的渠道不伪装成已接入 | 通过 | 四平台均为 `APPLICATION_PREPARED`，未创建假官方 Provider |

## 4. 商业合作验收对照

| 验收项 | 结果 | 说明 |
|---|---|---|
| QQ 音乐申请材料和正式联系准备 | 完成（材料） | `project-intro.zh-CN.md`、`qqmusic-application.zh-CN.md`；未提交、未联系 |
| 酷狗 SDK 资料与试用条件调查 | 完成（公开资料） | `kugou-application.zh-CN.md`；最新 SDK 文档/试用需商务联系，未取得 |
| 网易云和咪咕合作资料准备 | 完成（材料） | `netease-application.zh-CN.md`、`migu-application.zh-CN.md`；未提交 |
| 原创作者 10 人优先联系名单 | 完成（名单） | `creators-priority-10.json`、`invitation-template.zh-CN.md`；全部 `NOT_CONTACTED` |
| 实际提交回执 | 无 | 未提交 |
| 真实授权样板曲目 | 0 首 | 未取得任何授权 |

## 5. 必须回答的 10 个问题

1. **FuoEvolve 是否已经具备统一管理多个音乐平台曲库的基础？**
   是（工程原型层面）。已建立统一曲目/录音身份/来源能力/音质证据/权利绑定模型、跨来源合并器、统一播放路由原型和组合层统一搜索服务，并有 230 个内嵌样本及集成测试验证。但统一卡片尚未替换现有 UI，播放路由尚未接入实际播放器，属于“基础已具备、端到端接入未完成”。

2. **搜索结果是否能够准确识别同一录音？**
   在规则与证据范围内可以：综合 ISRC、音频指纹（字段与测试夹具已支持，未接真实指纹计算）、归一化标题、艺术家、专辑、时长、发行年份和版本标记，并输出置信度与状态；50 个录音识别样本通过。缺失时长/ISRC 时采用保守的 `UNCERTAIN`，不冒险合并。

3. **是否可以避免原唱、翻唱、现场版混淆？**
   可以。版本标记冲突直接判为 `DIFFERENT_RECORDING`；同名不同艺术家不合并；仅同名且艺术家缺失时保持 `UNCERTAIN` 不合并。Cover/Live/Remaster/伴奏/Remix 均作为独立版本展示。

4. **播放路由是否能够优先选择真实可用的高质量版本？**
   原型可以：先过滤授权、能力、完整曲目、登录/会员/地域、健康和地址有效性，再按用户本地选择 → 已授权在线 → 用户替换 → 官方合作 → 其他授权来源排序，同优先级按音质证据分排序；未授权、试听、外链不进入候选。尚未接入实际播放启动链路。

5. **是否能够在失败时自动回退？**
   原型可以：地址过期同一候选最多重试一次，其余失败有限切换到下一候选（最多 8 个候选），不无限重试，不切换到同名不同录音，全部失败返回用户友好提示。尚未在真实播放器上验证。

6. **本地曲库是否真正与在线曲库打通？**
   部分打通：本地资产模型、音频头解析、SHA-256、重复检测、本地-在线匹配器以及统一搜索服务中的本地/在线合并与匹配已实现并测试；但 Android/iOS/Desktop 现有扫描器尚未把音质/SHA-256 写入本地索引，现有本地库 UI 也未展示在线匹配结果。默认不把本地播放切换为在线播放。

7. **是否有实际取得授权的原创样板曲目？**
   没有。真实授权样板曲目 **0 首**。已交付导入工具、权利链模型、测试夹具（明确标记 `isTestFixture=true`、不进入生产曲库）、10 位优先联系名单和邀请模板；全部作者未联系。

8. **QQ 音乐和酷狗是否取得进一步合作机会？**
   没有取得实际合作机会。QQ 音乐与酷狗均已完成申请材料/公开 SDK 资料调查并标记 `APPLICATION_PREPARED`，但未实际提交、未联系、无回执、无 SDK 或沙盒。需要项目负责人实际提交并跟进。

9. **网易云和咪咕是否获得明确的官方接入答复？**
   没有。两者仅完成申请材料准备（`APPLICATION_PREPARED`），未提交、未联系、无官方答复。公开信息中网易云未明确第三方 App 完整曲目播放 API；咪咕“试听下载”为 IVR 语境不能推定为音乐下载许可。

10. **K6.14 应该优先开发哪个真正能够增加中文歌曲覆盖率的 Provider？**
    在当前没有取得任何主流平台官方授权的前提下，**不能**直接把 QQ/网易云/酷狗/咪咕的逆向或未授权接口做成 Provider。建议 K6.14 优先顺序：
    1. **原创授权曲库 Provider（`authorized-original`）落地**：在取得 3–5 首真实授权后，用 `AuthorizedCatalogImporter` + `UnifiedPlaybackRouter` 打通搜索→播放→下架/撤回闭环；这是唯一当前可完全合法掌控、能增加真实中文歌曲覆盖的路线。
    2. **同步推进 QQ 音乐 / 酷狗商务**：若任一平台给予正式授权或沙盒，优先接入该平台（QQ 音乐中文曲库价值最高），并建立独立试验模块验证真实播放。
    3. **现有合法开放来源补齐中文曲库**（公共领域/CC 授权中文录音等），但必须逐曲核验权利，不能用搜索命中冒充播放覆盖。
    4. 不建议继续为历史 13 目标堆砌空壳或未授权来源。

## 6. 遗留问题与风险

- 现有 Compose 搜索页未切换到统一卡片，普通用户当前看到的仍是旧结果列表；
- `UnifiedPlaybackRouter` 未接入 `PlaybackStartCoordinator` / `CrossProviderPlaybackFailover`，实际播放仍走原链路；
- 本地扫描器未写入音质/SHA-256，平台侧适配待完成；
- `desktopRuntime:compileKotlin` / `desktopApp:compileKotlin` 受本机缺少 JDK 25 toolchain 限制未验证（非 K6.13 改动引入；KMP 各模块桌面测试目标已通过）；
- 官方合作材料中的主体资质、联系方式、用户规模、商业化计划与播放量字段待项目负责人填写；
- 全部验收仍为本地自动化与编译，未做真机/模拟器/中国大陆网络验收（按任务书延期）。

## 7. 交付文件

- 11 份报告：`docs/k6-13-architecture-design.zh-CN.md`、`k6-13-canonical-track-model.zh-CN.md`、`k6-13-recording-identity.zh-CN.md`、`k6-13-search-merge.zh-CN.md`、`k6-13-playback-router.zh-CN.md`、`k6-13-quality-evidence.zh-CN.md`、`k6-13-local-library-enhancement.zh-CN.md`、`k6-13-original-catalog-import.zh-CN.md`、`k6-13-platform-partnership-status.zh-CN.md`、`k6-13-test-report.zh-CN.md`、`k6-13-final-acceptance.zh-CN.md`；
- 证据：`docs/evidence/k6-13/`（样本 JSON、平台申请材料、作者名单与邀请模板、测试日志、授权测试夹具、`manifest.json`）。
