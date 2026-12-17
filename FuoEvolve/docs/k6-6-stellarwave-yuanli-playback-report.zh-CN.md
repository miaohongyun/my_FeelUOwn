# K6.6 星澜与元力菌真实播放报告

> 本报告中的"音频响应/解码"是本机直连与 ffmpeg 解码证据，**不是 Android 播放器验收**；设备侧结果见 `k6-6-android-playback-acceptance.zh-CN.md`。

## 1. 星澜替代（ccMixter）

### 1.1 真实链路证据

`scripts/k6-6-acceptance.sh desktop`（报告 `build/k6-6-acceptance/20261217-124352-desktop.txt`）在 `--noproxy '*'` 直连下记录：

- 搜索 `https://ccmixter.org/api/query?f=json&search=piano&limit=5&sort=rank`：HTTP 200，`remote=109.236.89.136`；
- 详情按 `ids=25389` 重取：HTTP 200；
- 音频 Range 0-15：HTTP 206、`audio/mpeg`、16 字节；
- 本机 ffmpeg 解码 2 秒成功。

生产 Kotlin 解析器的 opt-in 测试 `K66CommunityProvidersRealApiTest.realCcMixterSearchResolveAudioAndDecode` 也走通搜索→重取→Range 206→解码路径（沿用 K6.5 `CommunityProvidersRealApiTest`）。

### 1.2 ccMixter 逐曲 CC 许可完整矩阵

新增 `CcLicenseMatrixTest`，对 7 种标准组合逐一验证解析与结构化映射：

| URL / 代码 | 解析结果 | 商用 | 演绎 | 下载 |
|---|---|---|---|---|
| `by/4.0` | CC BY | 允许 | 允许 | 拒绝（UNKNOWN） |
| `by-sa/4.0` | CC BY-SA | 允许 | 允许 | 拒绝 |
| `by-nc/4.0` | CC BY-NC | 禁止 | 允许 | 拒绝 |
| `by-nc-sa/4.0` | CC BY-NC-SA | 禁止 | 允许 | 拒绝 |
| `by-nd/4.0` | CC BY-ND | 允许 | 禁止 | 拒绝 |
| `by-nc-nd/4.0` | CC BY-NC-ND | 禁止 | 禁止 | 拒绝 |
| `publicdomain/zero/1.0` | CC0 | 允许 | 允许 | 拒绝 |

非标准许可（如 Sampling+）返回 `null`，Provider 保留原始 `licenseName`，`commercialUseAllowed`/`derivativesAllowed`/`redistributionAllowed` 全部保守为 false，不伪造标准 CC 标签。`ccLicenseDisplayName()` 修正了 CC0 被拼成 `CC CC0` 的展示问题。

`StellarwaveIndependentProvider` 映射结果：`licenseType="CC <code>"`（CC0 为 `CC0`）、`licenseSource="ccmixter-api:license_url"`、`downloadPermissionStatus=UNKNOWN`、`downloadLicense=false`、`playLicense=true`。下载门禁测试确认 `canDownloadTrack(track)==false`。

### 1.3 历史脚本许可证冲突与曲目许可分开记录

- 历史脚本仓库许可证冲突（仓库根 LICENSE 实测 GPL v3，与脚本头 MIT 声明冲突）属于**历史候选取证链**，记录于 K6.3/K6.4 报告和 `CommunityAdmissionLedger`，状态仍为 `STATIC_BLOCKED`。
- ccMixter **曲目级** CC 许可是另一条证据链，来自 `license_url`/`license_name` API 字段，仅描述社区上传作品的授权，不证明历史脚本可用，也不改变历史候选状态。
- `K66CommunityProviderRegistrationTest.stellarwaveHistoricalScriptLicenseConflictIsSeparateFromTrackLicense` 与 `K66TargetProgressMatrixTest` 对两者分离做断言：历史状态仍为 `STATIC_BLOCKED`，替代来源只写 ccMixter，`coverageNote` 明确"不覆盖星澜历史商业曲库"。

### 1.4 音频 Referer 在 Android 播放器的传递

ccMixter 音频缺少站内 Referer 会 403。`StellarwaveIndependentProvider.resolve()` 返回 `headers = mapOf("Referer" to "https://ccmixter.org/")`。已核对 Android 播放器代码链路：

- `FuoPlaybackService.createMediaSource()` 使用 `DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)`；
- `FuoPlaybackService.kt:568` 把 `payload.headers` 传入该链路；
- `AndroidCastStreamServer`、`AndroidDownloadRepository` 也转发 headers。

Mock 测试 `StellarwaveIndependentProviderTest.resolveRefreshesUrlAndPassesRefererHeaderForAudio` 与生产链路测试 `K65CommunitySearchToPlaybackFlowTest` 验证了 payload 带着 Referer。**真机 HTTP 抓包仍未执行**，此项只到代码证据 + Mock 层。

## 2. 元力菌替代（open.audio）

### 2.1 真实链路证据

`scripts/k6-6-acceptance.sh desktop` 记录：

- `https://open.audio/api/v2/tracks/?q=piano&page_size=10`：HTTP 200，`remote=135.181.165.35`；
- 详情 `/tracks/522802/`：HTTP 200；
- 曲目级 `listen_url` Range 0-15：HTTP 206、`audio/ogg`、16 字节；
- 本机 ffmpeg 解码 2 秒成功。

### 2.2 曲目级 CC 许可映射

- `OpenAudioTrack` 从曲目 API 的 `license` 字段（如 `cc-by-4.0`、`cc0-1.0`）解析标准 CC 组合；
- 新增 `CcLicenseMatrixTest.openAudioTrackLicenseMappingUsesTrackLevelLicenseCode` 覆盖 CC BY / BY-SA / BY-NC / CC0 与无许可：无许可曲目必须映射为 `UNKNOWN`，不再被写成 `NULL`；
- 修复 `JsonObject.text()` 把 JSON `null` 当作字符串 `"null"` 的缺陷（此前 `license: null` → `licenseType="NULL"`）；
- 所有元力菌曲目 `downloadLicense=false`、`downloadPermissionStatus=UNKNOWN`，下载门禁拒绝；`playLicense=is_playable`。

### 2.3 listen_url 有效期与重取、异常恢复

- `YuanliIndependentProvider.resolve()` 播放前调用 `/tracks/{id}/` 重新取**曲目级** `listen_url`，不复用搜索结果中的时效地址；
- upload 级 `?upload=...` 地址实测返回 500，解析器主动去掉该参数；
- 详情最多重试 3 次（有限重试），失败返回 null 进入上层跨 Provider 回退；取消异常原样抛出；
- 网络错误（非 2xx/异常/超时）分类为 `Network` 或 `UpstreamContractChanged`，空结果不误报为失败。

Mock 测试 `YuanliIndependentProviderTest.resolveRefreshesListenUrlFromDetailEndpoint` 与生产链路 `K65CommunitySearchToPlaybackFlowTest.openAudioSearchResolveFlowsThroughProductionRepository` 验证了重取行为。

## 3. 未完成的验收项

- Android 播放器持续播放（≥60 秒）、暂停/继续/切歌、锁屏后台播放：**未执行**（无设备）。
- 中国大陆家庭 Wi-Fi / 移动数据链路：**未执行**。
- 中文检索：ccMixter 与 open.audio 对 5 个中文关键词均返回 0 条（见 `k6-6-changqing-chinese-search-coverage.zh-CN.md`），属于曲库覆盖缺口，不是解析器缺陷。
- 真机 Referer 抓包：未执行；当前仅有代码链路与 Mock 证据。
