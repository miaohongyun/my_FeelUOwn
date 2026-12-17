# K6.5 13 个目标音源接入矩阵

> 阶段：K6.5 / A
> 工作分支：`work/android-community-discovery`
> 基线：`8dead1fb3ffa698ad15f5557e7df6695c06e6dba`（K6.4 完成点）
> 日期：2026-12-17
> 性质：真实工程接入状态说明。**不是全部完成声明**，未实现目标如实列出缺失接口 / 资源 / 授权。

## 1. 本阶段结论

13 个目标一个都没有删。按真实能力分三档：

| 状态 | 数量 | 目标 |
|---|---:|---|
| `DEFAULT_ENABLED`（独立来源 + 真实搜索/重取/音频响应/本机解码，进入默认启用集） | 3 | 长青、星澜、元力菌 |
| `REGISTERED_PARTIAL`（有真实 Provider，但只覆盖部分能力，不默认启用） | 1 | 念心（仅 30 秒官方试听） |
| `NOT_IMPLEMENTED`（保留目标，无空壳 Provider，不默认启用） | 9 | 全豆要、LX-玉宁熙、墨澜、星海、溯音、音乐下载器 V6、忆音、统一音乐源、Fish-Music |

关键事实：

- 3 个默认启用的替代 Provider 使用**彼此不同**的公开接口：Audius（长青替代）、ccMixter（星澜替代）、open.audio（元力菌替代），**不是把 Jamendo 复制成多个来源**；
- `changqing-independent` 已从 K6.4 的 Jamendo 改为 Audius，与既有 `jamendo` Provider 曲库不再重复；
- 9 个未实现目标没有创建任何空壳 Provider，`providerId = null`；
- 13 个历史候选的准入状态保持不变，`defaultExecutableIds()` 仍为空，历史脚本仍未进入正式信任目录或运行时；
- 默认启用集合从 K6.4 的 5 个（`netease`、`qqmusic`、`bilibili`、`modeb`、`jamendo`）扩展为 8 个（新增 3 个已验收独立替代源），通过 v2 一次性迁移补给老用户，不覆盖用户明确关闭意图。

## 2. 代码化单一事实来源

矩阵不是只写在文档里，已固化为生产模块代码：

- `provider/sourceupdate/src/commonMain/kotlin/org/feeluown/mobile/sourceupdate/K65CommunityTargetMatrix.kt`
  - `K65TargetState`：`DEFAULT_ENABLED` / `REGISTERED_PARTIAL` / `NOT_IMPLEMENTED`
  - `K65VerificationLevel`：`MOCK_TESTS` / `REAL_SEARCH` / `REAL_URL_RESOLVE` / `REAL_AUDIO_RESPONSE` / `REAL_DECODE` / `DEVICE_PLAYBACK`
  - `K65TargetRecord`：每个目标的展示名、历史候选、历史准入状态、独立来源、Provider ID、实现摘要、验证级别、是否默认启用、覆盖说明、阻塞项、下一步
  - `K65CommunityTargetMatrix`：`TARGET_COUNT = 13`、`records`、`defaultEnabledProviderIds()`、`registeredProviderIds()`、`incompleteRecords()`
- `provider/sourceupdate/src/commonTest/.../K65CommunityTargetMatrixTest.kt`（5 个用例）
  - 13 条记录唯一且不删减；
  - 历史状态与 `CommunityAdmissionLedger` 一致；
  - 默认启用记录必须有真实独立来源与 `REAL_SEARCH` / `REAL_URL_RESOLVE` / `REAL_AUDIO_RESPONSE` 证据；
  - 部分实现 / 未实现记录不得 `defaultEligible`，且不得伪造 `providerId`；
  - 任意两个目标不得共享 Provider ID 或独立来源，且来源不含 Jamendo。

`K65CommunityProviderRegistrationTest.matrixMatchesCodeDefaultsAndComposition` 进一步校验：矩阵的 `defaultEnabledProviderIds()` 与 `DEFAULT_ENABLED_PROVIDER_IDS` 中的 K6.5 新增源、`PROVIDER_DEFAULTS_ADDED_IN_V2` 以及 `ProviderComposition` 注册集合一致。

## 3. 13 目标逐项矩阵

| # | 目标 ID | 展示名 | 历史准入状态 | 独立来源 | Provider ID | K6.5 状态 | 验证级别 | 默认启用 |
|---:|---|---|---|---|---|---|---|---|
| 1 | `changqing` | 长青 | `STATIC_BLOCKED` | Audius API v1 | `changqing-independent` | `DEFAULT_ENABLED` | Mock + REAL_SEARCH + REAL_URL_RESOLVE + REAL_AUDIO_RESPONSE + REAL_DECODE | 是 |
| 2 | `stellarwave` | 星澜 | `STATIC_BLOCKED` | ccMixter API | `stellarwave-independent` | `DEFAULT_ENABLED` | Mock + REAL_SEARCH + REAL_URL_RESOLVE + REAL_AUDIO_RESPONSE + REAL_DECODE | 是 |
| 3 | `yuanli-decompiled` | 元力菌 | `SOURCE_NOT_FOUND` | open.audio API v2 | `yuanli-independent` | `DEFAULT_ENABLED` | Mock + REAL_SEARCH + REAL_URL_RESOLVE + REAL_AUDIO_RESPONSE + REAL_DECODE | 是 |
| 4 | `nianxin` | 念心 | `SOURCE_NOT_FOUND` | Apple iTunes Search（30 秒试听） | `nianxin-preview` | `REGISTERED_PARTIAL` | Mock + REAL_SEARCH + REAL_URL_RESOLVE + REAL_AUDIO_RESPONSE + REAL_DECODE | 否 |
| 5 | `qdy` | 全豆要 | `STATIC_BLOCKED` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 6 | `yuningxi` | LX-玉宁熙 | `STATIC_BLOCKED` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 7 | `molan` | 墨澜音乐源 | `STATIC_BLOCKED` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 8 | `xinghai` | 星海音乐源 | `SOURCE_NOT_FOUND` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 9 | `suyin` | 溯音 | `STATIC_BLOCKED` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 10 | `music-downloader-v6` | 音乐下载器 V6 | `STATIC_BLOCKED` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 11 | `yiyin` | 忆音 | `STATIC_NEEDS_REVIEW` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 12 | `tongyi` | 统一音乐源 | `SOURCE_NOT_FOUND` | — | — | `NOT_IMPLEMENTED` | — | 否 |
| 13 | `fish-music` | Fish-Music | `STATIC_BLOCKED` | — | — | `NOT_IMPLEMENTED` | — | 否 |

> 历史准入状态口径：`STATIC_BLOCKED=8`、`STATIC_NEEDS_REVIEW=1`、`SOURCE_NOT_FOUND=4`、`DEFAULT_ELIGIBLE=0`，与 K6.3 / K6.4 一致，K6.5 未改动任何历史脚本准入结论。

## 4. 已默认启用的 3 个独立替代 Provider

### 4.1 长青 → `changqing-independent`（Audius）

- 模块：`provider/changqing`
- 展示名：`长青替代 · Audius 开放曲库`
- 接口：`https://api.audius.co/v1`
  - 搜索：`GET /tracks/search?query=...&app_name=feeluown&limit=...`
  - 详情重取：`GET /tracks/{id}?app_name=feeluown`
  - 流地址：`GET /tracks/{id}/stream?app_name=feeluown`（302/307 到带时效签名的 CDN）
- 过滤：`is_streamable` / `is_available` 为 false 的曲目不出结果、不可解析；
- 许可：Audius 曲目许可字段常为 null，统一保守标 `UNKNOWN`，`downloadLicense=false`、`commercialUseAllowed=false`、`derivativesAllowed=false`、`redistributionAllowed=false`，`downloadPermissionStatus=UNKNOWN`；
- 播放前 `resolve()` 重新取详情，失败返回 `null`，不伪造播放地址；
- 覆盖说明：开放曲库替代，**不覆盖长青历史商业曲库**；详细整改见 `docs/k6-5-changqing-remediation.zh-CN.md`。

### 4.2 星澜 → `stellarwave-independent`（ccMixter）

- 模块：`provider/community`
- 展示名：`星澜替代 · ccMixter 开放曲库`
- 接口：`https://ccmixter.org/api/query`
  - 搜索：`?f=json&search=...&limit=...&sort=rank`
  - 详情：`?f=json&ids=...`
  - 音频：`files[].download_url`（只取 `file_nicname == "mp3"` 或 MIME 为 mpeg 且 HTTPS 的地址）
- 音频请求必须带 `Referer: https://ccmixter.org/`，`resolve()` 返回的 `headers` 已包含，否则源站 403；
- 许可：按 `license_url` 解析标准 CC（BY / BY-SA / BY-NC / BY-ND 等），`licenseSource = "ccmixter-api:license_url"`；无法解析时保守为 `UNKNOWN`；
- 覆盖说明：社区 CC 曲目，不覆盖星澜历史商业曲库；星澜上游仓库 GPL v3 与脚本头 MIT 冲突仍未澄清，但这不影响本独立实现（未复用其任何字节）。

### 4.3 元力菌 → `yuanli-independent`（open.audio / Funkwhale）

- 模块：`provider/community`
- 展示名：`元力菌替代 · open.audio 开放曲库`
- 接口：`https://open.audio/api/v2`
  - 搜索：`GET /tracks/?q=...&page_size=...`（实测 `search=` 参数无效，必须用 `q=`）
  - 详情：`GET /tracks/{id}/`
  - 流地址：曲目级 `listen_url`（`/api/v2/listen/{uuid}/`，302 到对象存储）；upload 级 `?upload=...` 实测 500，不使用
- 过滤：仅 `content_category == "music"` 且 `is_playable == true`，排除播客与非音乐；
- 许可：取 `license` 字段（如 `cc-by-4.0`、`cc0-1.0`），`licenseSource = "open-audio-api:license"`；下载权限 `UNKNOWN`；
- 覆盖说明：CC 许可社区音乐，不覆盖元力菌历史聚合曲库；中文关键词覆盖有限。

## 5. 部分实现：念心 → `nianxin-preview`

- 模块：`provider/community`
- 展示名：`念心替代 · Apple 30 秒试听`
- 接口：`https://itunes.apple.com`
  - 搜索：`/search?term=...&media=music&entity=song&limit=...`
  - 详情：`/lookup?id=...&entity=song`
  - 音频：`previewUrl`（30 秒官方试听，`audio/x-m4p`）
- 只保留 `kind == "song"` 且有 `previewUrl` 的结果；时长如实映射为 30,000 ms；
- 许可：`licenseType = "PREVIEW-ONLY"`、`downloadLicense = false`、`downloadPermissionStatus = DENIED`；
- `providerTags` 含 `preview-only`、`coverage:preview-30s`；
- 为什么**不默认启用**：只有 30 秒片段，不提供完整曲目，未达到完整播放验收；默认启用会让用户搜到歌却只能听 30 秒，属于误导。它保留在注册表中供用户手动开启与试听，并明确标注“30 秒试听”。

## 6. 未实现的 9 个目标与真实阻塞原因

这 9 项均**未创建 Provider**、`providerId = null`、`defaultEligible = false`、`verification = emptySet()`。历史脚本全部未执行、未复制、未反混淆。

| 目标 | 阻塞原因 | 下一步 |
|---|---|---|
| 全豆要 `qdy` | 历史脚本 `STATIC_BLOCKED`（会员绕过），不得复用；无可核验原作者发布链与脚本级授权；缺少可独立使用的完整曲库公开 API 或授权服务端 | 寻找合法公开接口或授权服务端，或由项目自建合法聚合后端 |
| LX-玉宁熙 `yuningxi` | 历史脚本 `STATIC_BLOCKED`（字符串表 + 控制流扁平化混淆）；Gitee 上游访问被拒绝，无法核对作者/版本/授权；无公开接口 | 取得可访问的未混淆版本与明确授权，或寻找合法替代接口 |
| 墨澜 `molan` | 历史脚本 `STATIC_BLOCKED`（39,490 处 `_0x` + 控制流扁平化 + 疑似截断）；仓库根 MIT 不等于脚本级授权，真实请求域名不可枚举 | 等待上游无混淆可核对版本，或寻找合法替代接口 |
| 星海 `xinghai` | 无原作者发布链、完整字节与脚本级授权；历史线索含卡密机制，禁止复现 | 等待作者公开无卡密版本，或寻找合法替代接口 |
| 溯音 `suyin` | 历史脚本 `STATIC_BLOCKED`（内嵌第三方 API Key，值已脱敏）；无脚本级授权，不得复用第三方凭据 | 取得自有授权接口与运行时注入凭据后独立实现 |
| 音乐下载器 V6 `music-downloader-v6` | 历史脚本 `STATIC_BLOCKED`（59,199 处 `_0x` + 2 处会员绕过）；无上游与 LICENSE 证据 | 放弃该字节复用，仅保留合法独立 Provider 路线 |
| 忆音 `yiyin` | 历史脚本 `STATIC_NEEDS_REVIEW`，唯一缺口为 `music.3e0.cn` 域名授权；域名控制者与服务端重定向未确认；仅有 `musicUrl` 无搜索/解析接口 | 补齐域名授权与服务端控制权证据后再评估独立实现 |
| 统一音乐源 `tongyi` | 未找到可验证的原作者、版本记录与脚本字节；无公开 API 或授权接口 | 先补齐可核验来源，或寻找合法替代接口 |
| Fish-Music `fish-music` | 历史脚本 `STATIC_BLOCKED`（47,587 处 `_0x`）；无未混淆授权版本；`@homepage` 指向客户端仓库而非音源作者仓库 | 等待上游未混淆版本或明确授权，或寻找合法替代接口 |

> 以上“缺少接口”是客观事实，不是不想做：在没有合法来源、授权或可验证接口的前提下，唯一能“实现”的方式就是复用被阻断的历史脚本或把现有来源改名冒充，这两者都被明确禁止。

## 7. 为什么没有把 Jamendo 复制成 13 个 Provider

- 3 个默认启用源分别调用 Audius、ccMixter、open.audio 三套完全不同的公开 API，域名、字段、许可模型、流地址形态都不同；
- `K65CommunityTargetMatrixTest.noTwoTargetsShareProviderOrSource` 校验任意两个目标不共享 Provider ID 或独立来源，且独立来源字符串不含 Jamendo；
- `K65CommunityProviderRegistrationTest.factoriesCreateProvidersWithDistinctSources` 校验 4 个 Factory 创建的 Provider 展示名互不相同且分别包含 Audius / ccMixter / open.audio / 30 秒试听；
- 未创建任何返回空结果或固定假的空壳 Provider。

## 8. 搜索到播放的真实链路

- 4 个新 Provider 全部注册在 `shared/src/commonMain/kotlin/org/feeluown/mobile/ProviderComposition.kt` 的 `factories()` 中；
- 通过 `KotlinProviderRepository` 进入统一 `ProviderRegistry`、`ProviderSearchRepository` 与搜索功能；
- `K65CommunitySearchToPlaybackFlowTest`（5 个用例，MockEngine 走生产 `createKotlinProviderRepository`）验证：
  - Audius / ccMixter / open.audio 的搜索与 `resolveTrack` 能经生产仓库返回结果和播放地址；
  - 试听 Provider 经仓库流转时仍保持 `PREVIEW-ONLY` / `preview-only` 身份，不冒充完整曲目；
  - 单个 Provider（ccMixter 500）失败时，`failure.providerId` 为对应来源且不吞掉其他来源结果。
- 真实网络验证（`FUOE_REAL_VERIFY=1` opt-in）与 `scripts/k6-5-acceptance.sh desktop` 输出见 `docs/k6-5-real-network-report.zh-CN.md`；
- 跨源播放回退、健康状态与同曲门禁沿用 K6.4 的 `CrossProviderPlaybackFailover` / `ProviderHealthTracker`，其测试在 K6.5 全量矩阵中继续通过。

## 9. 安全边界遵守情况

- 未执行任何社区脚本；
- 未复制、反混淆、翻译任何 BLOCKED 历史脚本的会员绕过 / SVIP / 卡密 / 内嵌凭据逻辑；
- 未把 Jamendo 曲库复制成多个来源；
- 未创建空壳 Provider；
- 未放宽 `SourceStaticPolicy`（1MB 安装上限）、Gateway、SSRF 或域名白名单；
- 未把历史脚本 `STATIC_BLOCKED` 改成可用，`defaultExecutableIds()` 仍为空；
- 未修改或合并 `master`。

## 10. 未完成项

1. 9 个目标未实现，阻塞原因见第 6 节；
2. 念心仅为 30 秒试听部分实现；
3. Android 模拟器 / 真机、App 播放器持续播放、中国大陆家庭 Wi-Fi / 移动数据、DNS / HTTPS / Range / 网络切换恢复均未完成设备验收（脚本与人工清单已准备，见 `docs/k6-5-device-acceptance-prep.zh-CN.md`）。

## 11. 全量测试与编译矩阵（提交前最终一次）

命令（JDK 17，`--no-daemon --continue`）：

```bash
./gradlew \
  :shared:desktopTest \
  :persistence:settings:desktopTest \
  :feature:providercatalog:desktopTest \
  :androidApp:testDebugUnitTest \
  :provider:sourceupdate:allTests \
  :provider:lxruntime:allTests \
  :provider:changqing:allTests \
  :provider:community:allTests \
  :feature:playback:allTests \
  :shared:compileAndroidMain \
  :androidApp:compileDebugKotlin \
  :shared:compileKotlinIosArm64 \
  :shared:compileKotlinIosSimulatorArm64 \
  :shared:compileTestKotlinIosArm64 \
  :shared:compileTestKotlinIosSimulatorArm64 \
  --no-daemon --continue
```

结果：`BUILD SUCCESSFUL in 2m 42s`（54 executed, 540 up-to-date），测试合计 **1,640 用例，0 失败，0 错误，0 跳过**。

| 任务 | 用例数 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|
| `shared:desktopTest` | 474 | 0 | 0 | 0 |
| `persistence:settings:desktopTest` | 6 | 0 | 0 | 0 |
| `feature:providercatalog:desktopTest` | 5 | 0 | 0 | 0 |
| `androidApp:testDebugUnitTest` | 34 | 0 | 0 | 0 |
| `provider:sourceupdate:desktopTest` + `testAndroidHostTest` | 251 + 244 = 495 | 0 | 0 | 0 |
| `provider:lxruntime:desktopTest` + `testAndroidHostTest` | 136 + 124 = 260 | 0 | 0 | 0 |
| `provider:changqing:desktopTest` + `testAndroidHostTest` | 7 + 6 = 13 | 0 | 0 | 0 |
| `provider:community:desktopTest` + `testAndroidHostTest` | 18 + 15 = 33 | 0 | 0 | 0 |
| `feature:playback:desktopTest` + `testAndroidHostTest` | 160 + 160 = 320 | 0 | 0 | 0 |
| **合计** | **1,640** | **0** | **0** | **0** |

编译结果：

- `:shared:compileAndroidMain`、`:androidApp:compileDebugKotlin` 通过；
- `:shared:compileKotlinIosArm64`、`:shared:compileKotlinIosSimulatorArm64` 通过（klib 编译，未做 framework link）；
- `:shared:compileTestKotlinIosArm64`、`:shared:compileTestKotlinIosSimulatorArm64` 通过；
- 说明：`provider:changqing:desktopTest` 中的 1 个真实 API 用例与 `provider:community:desktopTest` 中的 3 个真实 API 用例在未设置 `FUOE_REAL_VERIFY=1` 时只打印 SKIP 后返回，计入通过；真实网络证据来自单独 opt-in 运行，见 `docs/k6-5-real-network-report.zh-CN.md`。

## 12. 提交记录

- 代码与主体文档提交：`294835b08f022d1c1ca4dea66238c55f77456a42`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
