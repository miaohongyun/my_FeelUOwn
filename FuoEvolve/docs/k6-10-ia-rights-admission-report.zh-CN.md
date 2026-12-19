# K6.10 · Internet Archive 权利准入模型整改报告

## 1. 背景与问题

K6.9 已把版权链不明的条目隔离，但仍把 `licenseurl` 上出现的 Public Domain Mark（PDM）当作可直接播放/下载的依据，且“馆藏名称 + 许可文本”容易被视为权利链已核实。K6.10 按任务书 P0 重新建模：

- CC0 是权利人明确放弃权利；PDM 只是“作品已进入公有领域”的标注，不是许可，更不是下载授权；
- `audio_music` / `opensource_audio` / 78rpm 只是馆藏语境，不产生任何播放或下载权利；
- 上传者自填的 `licenseurl`、`rights`、`creator` 不能单独证明作者身份和授权链；
- 历史 78rpm 录音必须区分底层作品版权、录音制品权与数字化文件使用条件。

## 2. 实现

### 2.1 许可与权利状态分离

`InternetArchiveAdmission.kt`：

- `IaLicenseKind` 区分 `CC0`、`PUBLIC_DOMAIN_MARK`、`PUBLIC_DOMAIN_UNSPECIFIED`、`CC_BY` / `CC_BY_SA` / `CC_BY_NC` / `CC_BY_NC_SA` / `CC_BY_ND` / `CC_BY_NC_ND`、`UNKNOWN`。
- `IaLicenseInfo` 增加 `isKnown`、`requiresPublicDomainEvidence`、`requiresAttribution`、`nonCommercialOnly`、`noDerivatives`；`isPublicDomain` 只表示文本类别，不代表权利核实。
- `IaRightsStatus`：`VERIFIED_OPEN`（可进入普通播放）、`RECORDING_PD_WORK_UNVERIFIED`（仅录音制品 PD 依据，隔离）、`RIGHTS_UNVERIFIED`（证据不足，隔离）。
- `IaRightsBasis`：`CC0_DEDICATION`、`PUBLIC_DOMAIN_VERIFIED`、`AUTHOR_SELF_PUBLISHED`、`AUTHOR_EXPLICIT_PERMISSION`、`UNVERIFIED`。
- `evaluateIaRights(license, metadata, verifiedAt)` 按“许可可识别 → 保留权利/自认标签线索 → PDM 两层依据 → CC0 身份对应 → 标准 CC 作者本人/明确授权 → 78rpm 不自动放行”顺序判断；任一环节证据不足返回 `RIGHTS_UNVERIFIED` 或 `RECORDING_PD_WORK_UNVERIFIED`。

### 2.2 独立权利证据

新增 `RightsEvidence.kt`，每条结论携带：原始作品身份、作者、权利人、上传者、原始权利声明、许可/公有领域依据、作品版权依据、录音制品权依据、数字化文件使用条件、证据来源（`archive.org/metadata/{identifier}` 及具体字段）、核验状态、核验时间（`IA_RIGHTS_AUDIT_TIME = 2026-12-19T11:00:00+08:00`）和人类可读结论。播放结果、下载决策和报告共用同一份证据，不允许只凭馆藏名或许可 URL 推断。

### 2.3 分类处理

| 许可/场景 | 判定 |
|---|---|
| CC0 + 作者本人/权利人放弃声明且上传者身份对应 | `VERIFIED_OPEN`，`CC0_DEDICATION`，个人保存可放行 |
| CC0 但作者身份缺失、上传者与 creator 不一致 | `RIGHTS_UNVERIFIED`，不播放、不下载 |
| PDM / PDU + 作品与录音两层公有领域依据均核实 | `VERIFIED_OPEN`，`PUBLIC_DOMAIN_VERIFIED` |
| PDM 仅录音制品依据，底层作品未核验 | `RECORDING_PD_WORK_UNVERIFIED`，隔离 |
| CC BY / BY-SA 作者自发布或明确授权 | `VERIFIED_OPEN`，但保留署名；商业/演绎另行判断 |
| CC BY-NC / BY-ND 等 | 条件保留为 `CONDITIONAL_NONCOMMERCIAL`，不得按公有领域处理 |
| UNKNOWN / 保留权利 / 商业录音无可核实链 | `RIGHTS_UNVERIFIED`，默认拒绝 |

### 2.4 下载门禁

`RightsEvidence.kt` 新增 `iaPersonalDownloadAllowed()`、`iaDownloadPermissionStatus()`、`iaCommercialUseAllowed()`、`iaDerivativesAllowed()`：

- PDM 必须先得到 `PUBLIC_DOMAIN_VERIFIED` 才允许个人保存；
- CC0 需要 `CC0_DEDICATION` 或两层 PD 依据；
- CC BY 系列需要作者本人发布或明确授权，并保留署名；
- BY-NC / BY-ND 返回 `CONDITIONAL_NONCOMMERCIAL`，`evaluateDownloadPermission()` 仍为唯一权威判断；
- UNKNOWN 一律返回 `UNKNOWN`，被下载路径拒绝。

`OpenCollectionCatalogApi.kt` 的 `downloadAllowed` 改为 `allowDownload && rights.status == VERIFIED_OPEN && iaPersonalDownloadAllowed(...)`；`downloadConditions` 写出“保留署名 / 仅限非商业 / 禁止演绎”；`downloadEvidence` 写入集合、条件与核验时间。V6 的 `downloadPermissionStatus` 改为 `iaDownloadPermissionStatus(license, basis)`，不再把 PDM 直接写成允许下载。

## 3. 测试

| 文件 | 覆盖 |
|---|---|
| `K69InternetArchiveSecurityAndRightsTest` | CC0 自发布放行；CC0 无作者身份隔离；PDM 两层依据放行；PDM 仅录音依据隔离；播放边界二次校验 |
| `K69NewProvidersTest` | CC BY 自发布保留署名且个人下载可放行；BY-NC / BY-ND 条件保留；UNKNOWN 隔离且不可下载 |
| `K67ChineseCatalogApiTest` / `K67ChineseProviderTest` | 中文条目权利证据完整性、隔离条目不进入普通播放 |
| `K67PlaybackStabilityTest` / `K68ChinesePopAndHistoricalApiTest` | 429 归类 `RateLimited`，其它 HTTP 错误归类 `Upstream`，不把限流写成成功 |

桌面测试全部通过；`allTests` 与真实网络 opt-in 结果见 `k6-10-test-and-build-report.zh-CN.md`。

## 4. 真实网络复核（本机代理 `127.0.0.1:7897`，非直连、非大陆网络）

| 条目 | 新规则结论 | 证据 |
|---|---|---|
| `YuZhongping-YuSheng-2026`《余生》4 个文件 | `RIGHTS_UNVERIFIED` / `UNVERIFIED` | 上传者 `pingko2013@gmail.com` 与 creator「余忠平」不一致，仅有 CC BY 4.0 上游元数据，无作者本人发布或授权链 |
| `53196-2`《光明行》 | 隔离 | CC BY-NC-ND 4.0，78rpm 馆藏，底层作品未单独核验，不能等同公有领域 |
| `loc-jukebox-312598` 等 4 条 | `RECORDING_PD_WORK_UNVERIFIED` | 仅录音制品 PD 依据（1903 年出版 / MMA），底层作品未核验 |
| `lpmr-liu-fang` | `RIGHTS_UNVERIFIED` | PDM 1.0 但作品与录音两层依据均未核验 |
| `gaane-sune-ansune-...`（V6 前次抽样选中） | `VERIFIED_OPEN` / `CC0_DEDICATION` | 作者自发布、CC0，逐曲核实后 Range 206 与 ffmpeg 10 秒通过 |
| `retro-evolucion-15-programa-temapada-11`（V6 最终重跑选中） | `VERIFIED_OPEN` / `AUTHOR_SELF_PUBLISHED` | 作者自发布 CC BY-NC-ND，下载状态为 `CONDITIONAL_NONCOMMERCIAL`，Range 206 与 ffmpeg 10 秒通过 |
| `nizamdredd-belladonna`（溯音选中） | `VERIFIED_OPEN` / `AUTHOR_SELF_PUBLISHED` | 作者自发布 CC BY-NC-ND，保留非商业/禁止演绎条件，仅开放播放 |

原始日志：`docs/evidence/k6-10/real-k68-chinese-sources.log`、`real-k67-providers.log`、`real-k69-new-providers.log`（前次抽样）、`real-k69-new.xml`（最终重跑输出）。最终重跑中溯音生产搜索样本 20 条全部被隔离，测试如实打印并用已知通过准入的 `nizamdredd-belladonna` 复核播放链路，明确标注它不是本次搜索命中。

## 5. 边界与未解决项

- 权利核验基于公开元数据与静态审计时间，不是法律意见；不把“可通过网络访问”写成权利已核实。
- 现代中文流行真实可播放仍为 0；没有为补足指标放宽任何准入。
- 未执行 Android 播放器、中国大陆网络与设备专项；证据仅为桌面真实网络和本机解码。
