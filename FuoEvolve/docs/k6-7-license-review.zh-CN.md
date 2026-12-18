# K6.7 许可复核报告

日期：2026-12-18
分支：`work/android-community-discovery`
复核范围：K6.6 既有 6 个开放曲库来源（Audius、Free Music Archive、ccMixter、open.audio、Scott Buckley、OpenGameArt）+ K6.7 新增 5 个来源（Internet Archive、Wikimedia Commons、Incompetech、Open Music Archive、Openverse）
自动化回归：
- `shared/src/commonTest/kotlin/org/feeluown/mobile/K67LicenseReviewTest.kt`（4 个用例）
- `provider/community/src/commonTest/kotlin/org/feeluown/mobile/provider/community/CcLicenseMatrixTest.kt`（7 个用例）

## 1. 复核结论

1. **曲目级许可只来自上游明确字段/链接**：上游缺失、为空或非标准许可时一律保持 `UNKNOWN`，不推测、不补全。
2. **作品许可不等于项目下载授权**：本次复核的 11 个开放来源全部满足 `downloadLicense=false`、`personalCopyAllowed=false`、`platformDownloadAllowed=false`、`downloadPermissionStatus=UNKNOWN`，`canDownloadTrack()` 恒为 `false`。
3. **搜索页未取逐曲许可的来源不伪装已核实**：FMA、OpenGameArt 的搜索阶段标 `*-search:license-not-fetched`，只允许在线播放；FMA 曲目页解析器与 OpenGameArt 作品页解析器已覆盖标准 CC 解析，但不把未核实的许可写进搜索结果。
4. **试听片段与完整曲目隔离**：`nianxin-preview`（Apple iTunes 30 秒试听）为 `PREVIEW-ONLY`、`downloadPermissionStatus=DENIED`，不默认启用，不冒充完整曲目。
5. **历史 BLOCKED 脚本不执行、不复制、不反混淆**；不读取、不移植任何会员/付费/登录/DRM/卡密逻辑。
6. 本轮复核未发现需要放宽下载门禁的证据；`licenseVerifiedAt` 均保持 `null`，不伪造核验时间。

## 2. 复核总表

| 来源 | Provider ID | 许可证据来源（`licenseSource`） | 曲目许可类型 | 播放许可 | 下载许可状态 |
|---|---|---|---|---|---|
| Audius | `changqing-independent` | `audius-api:is_streamable` | `UNKNOWN`（接口不提供逐曲授权文件） | `playLicense = is_streamable` | `false` / `UNKNOWN` |
| Free Music Archive | `changqing-fma` | 搜索：`fma-search:license-not-fetched`；曲目页：`fma-track-page:license_url` | 搜索 `UNKNOWN`；曲目页解析标准 CC（如 BY-NC-SA） | `true` | `false` / `UNKNOWN` |
| ccMixter | `stellarwave-independent` | `ccmixter-api:license_url` | 标准 CC 显示名；非标准保留上游名称；缺失 `UNKNOWN` | 有标准 CC 或许可 URL 时为 `true` | `false` / `UNKNOWN` |
| open.audio | `yuanli-independent` | `open-audio-api:license` | 标准 CC 显示名；否则上游许可大写；缺失 `UNKNOWN` | `isPlayable` | `false` / `UNKNOWN` |
| Scott Buckley | `nianxin-scottbuckley` | `scottbuckley-wp:content-license-link`；缺失时 `scottbuckley-wp:missing-license-link` | 正文许可链接解析为 `CC BY`；缺失 `UNKNOWN` | `true` | `false` / `UNKNOWN` |
| OpenGameArt | `qdy-opengameart` | 搜索：`opengameart-search:license-not-fetched`；作品页解析 `CC0` 等 | 搜索 `UNKNOWN`；作品页 `parseDetail` 解析标准 CC | `true` | `false` / `UNKNOWN` |
| Internet Archive | `changqing-internetarchive` | `internet-archive:metadata:licenseurl` | 标准 CC；`Public domain` mark；无 `licenseurl` 条目丢弃 | 标准 CC 或 `Public domain` | `false` / `UNKNOWN` |
| Wikimedia Commons | `tongyi-wikimedia` | `commons:imageinfo:extmetadata` | `Public domain` 或标准 CC；其它不播放 | `Public domain` 或标准 CC | `false` / `UNKNOWN` |
| Incompetech | `yuningxi-incompetech` | `incompetech:faq:cc-by-4.0` | `CC BY`（4.0） | `true` | `false` / `UNKNOWN` |
| Open Music Archive | `fish-music-openmusicarchive` | `openmusicarchive:search-page:license` | 逐条 `Public Domain` 或标准 CC；未知丢弃 | `Public Domain` 或标准 CC | `false` / `UNKNOWN` |
| Openverse（仅注册） | `fish-music-openverse` | `openverse:api:license` | 标准 CC / CC0 / PDM；未知丢弃 | 标准 CC 或 `PublicDomain` | `false` / `UNKNOWN` |

> 说明：除 `nianxin-preview` 外，没有任何开放来源设置 `DownloadPermissionStatus.ALLOWED_PERSONAL` 或 `CONDITIONAL_NONCOMMERCIAL`。

## 3. 六个既有来源复核

### 3.1 Audius（`changqing-independent`）

- 实现：`provider/changqing/src/commonMain/kotlin/org/feeluown/mobile/provider/changqing/ChangqingIndependentProvider.kt`
- Audius 曲目由平台用户上传，接口只返回 `is_streamable`，不提供逐曲授权文件。`licenseType` 固定 `UNKNOWN`，`licenseSource="audius-api:is_streamable"`，`playLicense=isStreamable`。
- `commercialUseAllowed=false`、`derivativesAllowed=false`、`redistributionAllowed=false`；`downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`，原因写明“Audius 曲目许可未逐曲声明，下载权限未核实”。
- 回归：`K67LicenseReviewTest.audiusLicenseStaysUnknownAndStreamableOnly` 断言 `UNKNOWN`、`is_streamable`、可播放、不可下载、`canDownloadTrack=false`。

### 3.2 Free Music Archive（`changqing-fma`）

- 实现：`provider/community/.../ChangqingFmaProvider.kt`、`FmaCatalogApi.kt`
- 搜索页只给曲目信息，不给逐曲许可：搜索结果 `licenseType=UNKNOWN`、`licenseSource="fma-search:license-not-fetched"`、`playLicense=true`、`downloadLicense=false`、`UNKNOWN`。
- `FmaCatalogApi.parseTrackPage` 从曲目页 `<a rel="license">` 解析标准 CC：回归夹具 CC BY-NC-SA 4.0 → `standardLicense.code="BY-NC-SA"`、`licenseName="CC BY-NC-SA"`。
- 许可存在时 `licenseSource="fma-track-page:license_url"`；`commercialUseAllowed`/`derivativesAllowed`/`redistributionAllowed` 只按 CC 代码推导（NC 禁商用、ND 禁演绎）。
- 回归：`K67LicenseReviewTest.fmaSearchLicenseUnknownAndTrackPageLicenseParsed`。

### 3.3 ccMixter（`stellarwave-independent`）

- 实现：`provider/community/.../StellarwaveIndependentProvider.kt`、`CcMixterCatalogApi.kt`
- 许可来自 API 的 `license_url`（及名称字段）：标准 CC 用 `ccLicenseDisplayName(code)` 展示，非标准保留上游名称并保守设置标志；缺失为 `UNKNOWN`。
- `playLicense = license != null || licenseUrl.isNotBlank()`；`downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`；`commercialUseAllowed = license != null && "NC" !in code`、`derivativesAllowed = license != null && "ND" !in code`、`redistributionAllowed = license != null`。
- 回归：`CcLicenseMatrixTest.standardCcLicenseParserRecognizesAllSevenCombinations`、`ccMixterTrackMappingFollowsEachLicenseCombo`、`ccMixterNonStandardLicenseKeepsOriginalNameAndConservativeFlags`。

### 3.4 open.audio（`yuanli-independent`）

- 实现：`provider/community/.../YuanliIndependentProvider.kt`、`OpenAudioCatalogApi.kt`
- 许可来自 API 曲目级 `license` 字段：标准 CC 用展示名；否则保留上游大写文本；缺失 `UNKNOWN`。`licenseSource="open-audio-api:license"`。
- `playLicense = isPlayable`；`downloadLicense=false`、`UNKNOWN`；商用/演绎/再分发只按标准 CC 代码推导，非标准一律保守 `false`。
- 回归：`CcLicenseMatrixTest.openAudioTrackLicenseMappingUsesTrackLevelLicenseCode`。

### 3.5 Scott Buckley（`nianxin-scottbuckley`）

- 实现：`provider/community/.../NianxinFullProvider.kt`、`ScottBuckleyCatalogApi.kt`
- 许可从 WordPress 曲目正文的许可链接解析：`licenseSource="scottbuckley-wp:content-license-link"`；测试夹具解析为 `CC BY`、`licenseUrl=https://creativecommons.org/licenses/by/4.0`，`attribution` 保留 “by Scott Buckley … CC-BY 4.0”。
- 正文缺许可链接时不猜测：`licenseType=UNKNOWN`、`licenseSource="scottbuckley-wp:missing-license-link"`、`commercialUseAllowed=false`、`derivativesAllowed=false`、`redistributionAllowed=false`，仍只允许在线播放。
- 两种分支均 `downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`、`canDownloadTrack=false`。
- 回归：`K67LicenseReviewTest.scottBuckleyLicenseComesFromPostContentAndMissingLicenseIsConservative`。

### 3.6 OpenGameArt（`qdy-opengameart`）

- 实现：`provider/community/.../QdyOpenGameArtProvider.kt`、`OpenGameArtCatalogApi.kt`
- 搜索页不展示逐作品许可：搜索结果 `licenseType=UNKNOWN`、`licenseSource="opengameart-search:license-not-fetched"`、`playLicense=true`、`downloadLicense=false`、`UNKNOWN`。
- 作品页解析：`OpenGameArtCatalogApi.parseDetail` 解析 `dcterms.title`、`dcterms.creator`、`field-name-field-art-licenses` 中的 CC 链接（测试夹具 CC0）与完整音频地址；`resolve()` 播放前重取作品页，用最新音频地址与作者构造 payload。
- 曲目结构许可保持搜索阶段的保守值，不把未在搜索阶段核实的作品页许可回填为已核实；下载仍 `false`/`UNKNOWN`。
- 回归：`K67LicenseReviewTest.openGameArtSearchUnknownAndDetailLicenseParsed`。

## 4. K6.7 新增来源复核

### 4.1 Internet Archive（`changqing-internetarchive`）

- 实现：`provider/community/.../ChangqingInternetArchiveProvider.kt`、`InternetArchiveCatalogApi.kt`
- 搜索只取带 `licenseurl:*` 的音频条目；解析时无 `licenseurl` 的条目直接丢弃；排除 `jamendo-*` 镜像，避免与 Jamendo 曲库重复。
- 许可来自条目元数据 `metadata.licenseurl`：标准 CC 由 `parseStandardCcLicense` 解析；`licenseName` 含 `public domain` 时记为 `Public domain`；其余 `UNKNOWN`。
- `playLicense = license != null || licenseType == "Public domain"`；`commercialUseAllowed`/`derivativesAllowed`/`redistributionAllowed` 只按标准 CC 推导；`downloadLicense=false`、`UNKNOWN`。
- 回归：`K67ChineseCatalogApiTest.internetArchiveParsesOnlyLicensedOriginalAudioFiles`、`K67ChineseProviderTest.internetArchiveMapsLicenseAndRefreshesAudioBeforePlayback`、`K67CommunitySearchToPlaybackFlowTest.internetArchiveSearchResolveFlowsThroughProductionRepository`（CC0 曲目仍 `canDownloadTrack=false`）。

### 4.2 Wikimedia Commons（`tongyi-wikimedia`）

- 实现：`provider/community/.../TongyiWikimediaProvider.kt`、`WikimediaCommonsCatalogApi.kt`
- 许可来自 `imageinfo.extmetadata`（`LicenseShortName` / `LicenseUrl` / `Artist` / `UsageTerms`），做 HTML 实体与标签清理。
- 只收 `audio/*` 且地址为 `https://upload.wikimedia.org/` 的文件；`missing` 与非音频过滤。
- `playLicense = license != null || isPublicDomain`；`licenseSource="commons:imageinfo:extmetadata"`；`downloadLicense=false`、`UNKNOWN`。
- 回归：`K67ChineseCatalogApiTest.wikimediaCommonsParsesAudioAndIgnoresImages`、`K67ChineseProviderTest.tongyiCommonsMapsPublicDomainAndPassesUserAgent`、`K67CommunitySearchToPlaybackFlowTest.wikimediaSearchResolveFlowsThroughProductionRepository`（Public domain 仍 `canDownloadTrack=false`）。

### 4.3 Incompetech（`yuningxi-incompetech`）

- 实现：`provider/community/.../YuningxiIncompetechProvider.kt`、`IncompetechCatalogApi.kt`
- 目录 `pieces.json` 不逐曲提供许可字段；来源站点 FAQ 明示作品为 CC BY 4.0，因此统一映射：
  - `licenseType="CC BY"`、`licenseUrl="https://creativecommons.org/licenses/by/4.0/"`、`licenseSource="incompetech:faq:cc-by-4.0"`；
  - `attribution` 保留 `"title" Kevin MacLeod (incompetech.com) Licensed under Creative Commons: By Attribution 4.0 …`；
  - `playLicense=true`、`commercialUseAllowed=true`、`derivativesAllowed=true`、`redistributionAllowed=true`（仅表示 CC BY 4.0 条款本身）；
  - `downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`，原因写明“曲目许可为 CC BY 4.0，但项目下载授权未逐曲核验，不自动允许下载”。
- 回归：`K67IncompetechAndOpenMusicArchiveTest.incompetechProviderMapsCcByLicenseAndRefreshesBeforePlayback`、`K67CommunitySearchToPlaybackFlowTest.incompetechSearchResolveFlowsThroughProductionRepository`（CC BY 曲目仍 `canDownloadTrack=false`）。

### 4.4 Open Music Archive（`fish-music-openmusicarchive`）

- 实现：`provider/community/.../FishMusicOpenMusicArchiveProvider.kt`、`OpenMusicArchiveCatalogApi.kt`
- 逐条解析检索页 `License:` 链接：`Public Domain`（URL 含 `public_domain` 或文本含 `public domain`）或标准 CC；其它/未知许可的条目在解析阶段直接丢弃。
- `licenseSource="openmusicarchive:search-page:license"`；`playLicense = isPublicDomain || license != null`；`downloadLicense=false`、`UNKNOWN`。
- 回归：`K67IncompetechAndOpenMusicArchiveTest.openMusicArchiveParsesPerEntryLicenseDurationAndSkipsUnknown`、`openMusicArchiveSearchPostsFormAndProviderRefreshesBeforePlayback`、`K67CommunitySearchToPlaybackFlowTest.openMusicArchiveSearchResolveFlowsThroughProductionRepository`（Public domain 仍 `canDownloadTrack=false`）。

### 4.5 Openverse（`fish-music-openverse`，仅注册不默认启用）

- 实现：`provider/community/.../FishMusicOpenverseProvider.kt`、`OpenverseAudioCatalogApi.kt`
- 只请求 `license=cc0,pdm,by,by-sa`；只收同时具备明确 `license` 与 https `url` 的条目；未知/非标准许可丢弃。
- `licenseSource="openverse:api:license"`；`playLicense = license != null || isPublicDomain`；`downloadLicense=false`、`UNKNOWN`；保留聚合来源身份 `source-identity:openverse:{source}`，不把聚合器冒充独立曲库。
- 未通过验收：本机直连失败；经本机代理匿名检索中文关键词返回 HTTP 200 `result_count=0`（此前遇到 HTTP 429 限流）；不在 `DEFAULT_ENABLED_PROVIDER_IDS` 与 `DEFAULT_PROVIDER_ORDER_IDS`。
- 回归：`K67ChineseCatalogApiTest.openverseParsesLicenseAndKeepsAggregatorIdentity`、`K67ChineseProviderTest.fishMusicOpenverseKeepsAggregatorIdentityAndRechecksDetail`、`K67CommunitySearchToPlaybackFlowTest.openverseIsRegisteredButThrottlingIsReportedInsteadOfFakeSuccess`。

## 5. 统一下载门禁复核

- 权威判断：`core/model/src/commonMain/kotlin/org/feeluown/mobile/TrackLicense.kt` 的 `evaluateDownloadPermission(track)` 与 `canDownloadTrack(track)`。
- 放行条件（全部满足才允许）：
  1. `license.downloadLicense == true`；
  2. `license.personalCopyAllowed == true`；
  3. `license.platformDownloadAllowed == true`；
  4. `downloadPermissionStatus` 为 `ALLOWED_PERSONAL` 或 `CONDITIONAL_NONCOMMERCIAL`；
  5. 若为 `CONDITIONAL_NONCOMMERCIAL`，还需 `commercialUseAllowed == false` 且 `attribution` 非空。
- 本轮 11 个开放来源均不满足第 1–3 条，且状态恒为 `UNKNOWN`（`nianxin-preview` 为 `DENIED`），因此 `canDownloadTrack()` 全部为 `false`。
- 判断顺序明确不读取 `playLicense`：可播放与可下载彻底分离；不因“有 CC 标签”“有播放地址”或“可在线收听”推导下载权。

## 6. 遗留边界与未覆盖事项

1. **不是法律意见**：本报告只核对程序读取到的上游许可字段与项目内门禁行为，不构成对任何平台服务条款的完整法律审查。
2. **平台下载条款未逐曲核实**：即使作品为 CC0/Public domain/CC BY，本项目下载方式的平台授权仍标 `UNKNOWN`，不自动放行。
3. **许可核验时间未记录**：所有来源 `licenseVerifiedAt=null`，未伪造核验时间。
4. **FMA/OpenGameArt 搜索阶段许可未取**：只允许在线播放；若后续要在 UI 显示逐曲许可，需要在播放前重取曲目页/作品页并同步更新许可结构，本轮不擅自改写。
5. **Audius 无逐曲授权文件**：保持 `UNKNOWN` 与不可下载，不把 `is_streamable` 解释为许可。
6. **代理与设备边界**：Internet Archive 与 Wikimedia Commons 只有本机代理网络证据，无直连与中国大陆网络证据；本阶段明确禁止真机/模拟器播放验收，Android 播放器与大陆网络仍待最终验收专项。
