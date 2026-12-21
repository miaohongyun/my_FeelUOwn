# K6.14 最终验收报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`
> 基线 HEAD：`4279c093d8aea88da01324f28b702a723a86f5d1`
> master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未修改）
> 主体提交 SHA：`d328d317e029cf92040b01c6d5c462e81c93ee17`

## 1. 最终决策

### 总体决策：**PARTIAL**

- **工程状态：GO**——统一搜索进入真实 Compose 页面，统一播放路由进入生产播放链，回退候选阶段在既有播放链中运行，三端本地扫描写入音质与 SHA-256，授权导入器严格准入，自动化测试与三端构建全部通过。
- **曲库状态：NO-GO**——真实原创授权歌曲 0 首，没有完成“搜索 → 识别 → 播放 → 音质展示 → 撤回/下架”的真实授权样板闭环。
- **商务合作状态：未取得**——QQ 音乐、酷狗、网易云、咪咕均为 `APPLICATION_PREPARED`，未提交、无回执、无 SDK。
- 按任务书标准：工程 GO 但曲库 GO 不成立，因此总体为 PARTIAL。

## 2. 工程验收对照

| 验收项 | 结果 | 证据 |
|---|---|---|
| CanonicalTrack ID 规则修正 | 通过 | `StableCatalogIdentity.kt`、`CatalogIdentityHardeningTest` |
| RecordingIdentity 生产级加固 | 通过 | 30 个版本冲突样本、语言版本识别 |
| 统一搜索服务接入真实 UI | 通过 | `SearchScreen.kt`、`ProviderSearchTab.Unified`、`UnifiedCatalogSearchAdapterTest` |
| UnifiedPlaybackRouter 接入真实播放链路 | 通过 | `UnifiedPlaybackRoutePlanner.kt`、`PlaybackSmartReplacementPolicy.kt` |
| 至少一个真实播放器执行回退流程 | 通过（生产链自动化） | `CrossProviderPlaybackFailoverTest`、`ProviderPlaylistFeatureTest`；未做真机 |
| 本地扫描器真正写入音质和 SHA-256 | 通过 | Android/iOS/Desktop 三端扫描器与持久化字段 |
| 授权导入器严格准入 | 通过 | `AuthorizedCatalogImporterTest` |
| 现有功能无回归 | 通过 | 全量 3,491 次执行 0 失败 |
| Android/iOS/Desktop 编译完成 | 通过 | `docs/evidence/k6-14/` 构建日志 |
| Desktop JDK 25 工具链问题 | 本机解决 | 本机 JDK 25，不进仓库，Gradle 显式指定路径 |

## 3. 曲库与商务验收

| 项目 | 结果 | 说明 |
|---|---|---|
| 真实授权样板歌曲 | 0 首 | 未取得作者授权 |
| 原创作者联系 | 0 位 | K6.13 名单仍为未联系 |
| QQ 音乐 | APPLICATION_PREPARED | 未提交、无回执、无 SDK |
| 酷狗 | APPLICATION_PREPARED | 未提交、无回执、无 SDK |
| 网易云 | APPLICATION_PREPARED | 未提交、无回执、无 SDK |
| 咪咕 | APPLICATION_PREPARED | 未提交、无回执、无 SDK |
| 官方 SDK Provider | 0 个 | 适配器明确不可用 |

## 4. 必须回答的 11 个问题

1. **统一搜索是否真正替换了旧搜索展示链路？**
   部分替换。统一曲库已作为独立页签和综合结果分区进入真实 Compose 搜索页，卡片可直接播放；旧歌曲/歌手/专辑/歌单结果仍保留，未粗暴删除。因此不是“完全替换旧链路”，而是“统一卡片进入主链路并成为默认可见的一部分”。

2. **同一录音跨来源是否有稳定 ID？**
   有条件地具备。ISRC 使用 `rec-isrc-*`，音频指纹使用 `rec-fp-*`，均为非临时稳定 ID；多来源一致证据使用 `rec-ev-*` 且标记 provisional；来源级 ID 使用 `src-*` 且标记 provisional。没有可靠证据时不强行永久化。

3. **不同录音是否能够保持分离？**
   能。版本冲突（原唱/翻唱/现场/Remaster/Remix/伴奏/语言版本/不同发行）直接判不同录音；同名但艺术家、专辑、时长或证据不一致时不会合并；30 个冲突样本通过。

4. **统一播放路由是否进入实际播放器？**
   是。`UnifiedPlaybackRoutePlanner` 在 `PlaybackSmartReplacementPolicy` 中生成排序候选，`CrossProviderPlaybackFailover` 使用这些候选，`PlaybackStartCoordinator` 启动既有平台播放器。路由器只做决策，不重写 resolver 与播放器。

5. **失败回退是否在真实播放链路运行？**
   是（生产链自动化层面）。预排序候选会进入 failover 的候选阶段；全量测试发现并修复了预排序非空导致候选阶段关闭的回归。未做真机音频输出验收，不能把自动化通过写成设备播放成功。

6. **Android/iOS/Desktop 本地扫描是否真正记录音质和 SHA-256？**
   是。Android 写 DB 新字段并重建缺 SHA 的旧索引；Desktop 写 index/override JSON；iOS 只对原生可读 `file://` 文件读取头部与 SHA，`ipod-library://` 保持 UNKNOWN。三端都不在主线程整文件读取。

7. **授权导入器是否能拒绝不完整的权利链？**
   能。生产条目必须具备词曲、录音制品、表演者、第三方声库、撤权机制、母带/授权文件 SHA 验证、作者联系证据、审核状态和各项许可证据；任一缺失即拒绝。测试夹具不能进入生产曲库。

8. **是否取得真实原创授权歌曲？**
   没有。真实授权歌曲 0 首，授权文件 0 份，作者联系 0 位。没有用 Mock、测试夹具或公共领域器乐冒充中文原创曲库。

9. **QQ音乐、酷狗、网易云、咪咕的合作进展如何？**
   四平台均停留在 `APPLICATION_PREPARED`，申请材料已准备但未提交、未联系、无回执、无 SDK。未创建假 Provider，也未修改默认音源集合。

10. **FuoEvolve 是否开始具备普通用户能够直接使用的统一音乐体验？**
    开始具备链路，但不具备新增真实中文曲库覆盖。用户已能在搜索页看到统一卡片并播放可播放来源，播放失败可有限回退；然而没有取得新的真实中文授权歌曲，主流平台也无官方授权，因此“体验框架可用、曲库覆盖未突破”。

11. **K6.15 最值得投入的真实中文曲库渠道是什么？**
    首要是**原创授权曲库闭环**：由项目负责人实际联系 K6.13 的优先作者，取得 3–5 首中文原创歌曲的原始音源、完整权利链与授权文件，用本阶段导入器完成搜索→识别→播放→音质展示→下架/撤回。若 QQ 音乐等平台先给正式 SDK/沙盒，则同步升级为最高优先。不要继续堆空壳 Provider，也不要把未授权接口、历史 BLOCKED 脚本或公共领域器乐冒充中文曲库。

## 5. 遗留风险

- 真机、模拟器、ADB、设备抓包、设备网络切换与中国大陆网络验收仍未做；
- iOS Swift 原生层未在 Windows 编译，iOS klib 编译不等于 App 链接成功；
- 真实网络搜索耗时、播放地址解析与回退耗时未测；
- 现代中文流行真实可播放覆盖仍为 0；
- 四平台合作需项目负责人实际授权、提交和跟进。

## 6. 交付文件

- 11 份 `docs/k6-14-*.zh-CN.md` 报告；
- `docs/evidence/k6-14/`：测试与构建日志、性能数据、身份/搜索/播放/本地/授权/平台证据、`manifest.json`；
- 主体提交 SHA：`d328d317e029cf92040b01c6d5c462e81c93ee17`。
