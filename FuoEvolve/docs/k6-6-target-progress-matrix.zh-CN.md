# K6.6 13 个目标音源进展矩阵

> 阶段：K6.6（13 个目标持续接入、长青能力增强与 Android 真实播放验收）。
> 分支：`work/android-community-discovery`；K6.5 基线 `9c61da74a9c0e4947f91823d6e71b931ee36229f`。
> 代码化单一事实来源：`provider/sourceupdate/src/commonMain/kotlin/org/feeluown/mobile/sourceupdate/K66TargetProgressMatrix.kt`。

## 1. 结论摘要

| 项目 | K6.5 | K6.6 |
|---|---|---|
| 已实现且默认启用的目标 | 3（长青、星澜、元力菌） | **5**（+念心、全豆要） |
| 长青独立来源 | 1（Audius） | **2**（Audius + Free Music Archive） |
| 部分能力（试听） | 念心 1 个 | 念心 1 个（独立保留，不默认启用） |
| 未实现但保留的目标 | 9 | **8**（LX-玉宁熙等，未删除任何一项） |
| 默认启用 Provider 数 | 8 | **11**（新增 `changqing-fma`、`nianxin-scottbuckley`、`qdy-opengameart`） |
| 默认迁移版本 | 2 | **3** |
| 历史候选默认资格 | 0 | 0（`CommunityAdmissionLedger.defaultEligibleIds()` 仍为空） |
| Android 播放器验收 | 未执行 | **未执行**（无设备） |
| 中国大陆网络验收 | 未执行 | **未执行**（仅有本机直连） |

**关键边界**：新增的是与历史音源完全不同的合法公开曲库 Provider，不是接入历史 BLOCKED 脚本；历史候选准入状态没有被放宽，`defaultExecutableIds()` 仍为空。

## 2. 13 项逐项进展

| 目标 | 历史状态 | K6.6 阶段 | Provider / 独立来源 | 已取得验证 | 缺口 |
|---|---|---|---|---|---|
| 长青 | STATIC_BLOCKED | 默认启用 | `changqing-independent`（Audius API v1）+ `changqing-fma`（Free Music Archive 公开页面） | Mock、真实搜索、URL 重取、Range 206、ffmpeg 解码 2s | 设备与大陆网络；不覆盖历史商业曲库 |
| 星澜 | STATIC_BLOCKED | 默认启用 | `stellarwave-independent`（ccMixter API） | Mock、真实搜索、URL 重取、Range 206、ffmpeg 解码 2s；逐曲 CC 许可矩阵 | 设备与大陆网络；中文检索为空 |
| 元力菌 | SOURCE_NOT_FOUND | 默认启用 | `yuanli-independent`（open.audio API v2） | Mock、真实搜索、URL 重取、Range 206、ffmpeg 解码 2s；曲目级 CC 映射 | 设备与大陆网络；中文检索为空 |
| 念心 | SOURCE_NOT_FOUND | **默认启用（新）** | `nianxin-scottbuckley`（Scott Buckley WP REST，完整曲目）+ `nianxin-preview`（Apple 30 秒试听，保留） | Mock、真实搜索、URL 重取、Range 206、ffmpeg 解码 2s；CC BY 4.0 | 设备与大陆网络；中文流行完整曲目仍缺 |
| 全豆要 | STATIC_BLOCKED | **默认启用（新）** | `qdy-opengameart`（OpenGameArt 公开作品页，逐作品 CC） | Mock、真实搜索、URL 重取、Range 206、ffmpeg 解码 2s | 设备与大陆网络；曲库以游戏/器乐为主 |
| LX-玉宁熙 | STATIC_BLOCKED | 未实现 | 无 | 来源调查 | 历史脚本字符串表 + 控制流扁平化混淆；Gitee 上游拒绝访问；无可独立验证公开接口 |
| 墨澜音乐源 | STATIC_BLOCKED | 未实现 | 无 | 来源调查 | 39,490 处 `_0x` + 控制流扁平化 + 疑似截断；仓库根 MIT 不等于脚本级授权；真实域名不可枚举 |
| 星海音乐源 | SOURCE_NOT_FOUND | 未实现 | 无 | 来源调查 | 无原作者发布链与脚本级授权；历史线索含卡密机制，禁止复现 |
| 溯音 | STATIC_BLOCKED | 未实现 | 无 | 来源调查 | 历史脚本内嵌第三方 API Key（值已脱敏），不可复制；探测到的公开接口需自有凭据或不可直连 |
| 音乐下载器 V6 | STATIC_BLOCKED | 未实现 | 无 | 来源调查 | 59,199 处 `_0x` + 2 处会员绕过；无上游来源与 LICENSE；不得反混淆复用 |
| 忆音 | STATIC_NEEDS_REVIEW | 未实现 | 无 | 来源调查 | `music.3e0.cn` 域名授权与服务端控制权未确认，仅有 musicUrl，无搜索/解析接口 |
| 统一音乐源 | SOURCE_NOT_FOUND | 未实现 | 无 | 来源调查 | 无可验证原作者、版本与脚本字节；无可独立使用公开 API |
| Fish-Music | STATIC_BLOCKED | 未实现 | 无 | 来源调查 | 47,587 处 `_0x`；`@homepage` 指向客户端仓库而非音源作者；无未混淆授权版本 |

13 项目标 ID 与展示名在矩阵中均唯一，未删除任何一项；`K66TargetProgressMatrixTest` 对 ID 集合、历史状态与准入账单一一校验。

## 3. 本阶段新增的生产代码

- `provider/community/src/commonMain/.../FmaCatalogApi.kt`、`ChangqingFmaProvider.kt`：`changqing-fma`。
- `provider/community/src/commonMain/.../ScottBuckleyCatalogApi.kt`、`NianxinFullProvider.kt`：`nianxin-scottbuckley`；`nianxin-preview` 保留独立试听身份。
- `provider/community/src/commonMain/.../OpenGameArtCatalogApi.kt`、`QdyOpenGameArtProvider.kt`：`qdy-opengameart`。
- `CommunityHttpSupport.kt` 增加 HTML 实体/标签解码与 CC 展示名归一化（修正 `CC CC0`）。
- `ProviderComposition.kt` 注册三个新工厂；`AppSettingsContracts.kt` 默认集 11 个、迁移版本 3、`PROVIDER_DEFAULTS_ADDED_IN_V3`、历史默认集追加 v2 时代集合。
- 解析修复：`JsonNull` 不再被当作字符串 `"null"`（曾使 open.audio 无许可曲目展示为 `NULL`）；OpenGameArt 完整音频 URL 支持查询串，且继续排除 `/styles/` 与 `audio_preview`。

## 4. 验证分层口径

代码矩阵把每类证据分开记录，**不互相替代**：

- `MOCK_TESTS`：离线 MockEngine 测试，已覆盖全部 5 个已实现目标；
- `REAL_SEARCH` / `REAL_URL_RESOLVE` / `REAL_AUDIO_RESPONSE`：本机直连真实公开接口验证（脚本 + 生产 Kotlin 解析器 opt-in 测试均通过）；
- `REAL_DECODE`：本机 ffmpeg 解码 2 秒，**不是 App 播放器**；
- `ANDROID_PLAYER`：未取得（无模拟器/真机）；
- `MAINLAND_NETWORK`：未取得（无大陆家庭 Wi-Fi / 移动数据设备）。

任何已实现目标都不得写成"播放器播放验收通过"或"中国大陆网络成功"。

## 5. 下一步

1. 取得 Android 真机/模拟器后执行 `scripts/k6-6-acceptance.sh android|emulator`，逐项确认默认 11 源、60 秒持续播放、锁屏后台、断网恢复、Wi-Fi↔移动数据切换、失败回退、来源名称与下载许可显示。
2. 在大陆网络环境复跑桌面脚本并记录设备/网络标识。
3. 对 8 个未实现目标继续寻找不重复的合法公开接口或取得可核验的未混淆授权版本；在此之前不得创建空壳 Provider、不得写入默认集。
