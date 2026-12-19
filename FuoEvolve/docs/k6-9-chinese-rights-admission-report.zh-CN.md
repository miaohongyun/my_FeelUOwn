# K6.9 · 中文商业录音授权链隔离报告

## 1. 问题与整改目标

K6.8 的 `yiyin-chinesepop` 与 `xinghai-historical` 仅凭 Internet Archive 条目的 `licenseurl` 就允许播放。审查发现：

- 上游 `licenseurl` 是上传者填写的元数据声明，不能自动证明上传者拥有版权或有权授权；
- 王菲、彭羚等现代商业录音，若无法核实上传者授权链，不得仅凭 CC 标记进入普通用户可播放结果；
- Public Domain Mark、CC0、CC BY、CC BY-NC、CC BY-ND 等许可必须分别解析与展示，不能与权利状态混为一谈。

本阶段在不降低版权准入的前提下，把“许可种类”和“版权/授权链状态”拆成两个维度，并把隔离逻辑落到生产解析链路。

## 2. 实现

新增 `provider/community/.../InternetArchiveAdmission.kt`：

- `IaLicenseKind`：`CC0`、`PUBLIC_DOMAIN_MARK`、`PUBLIC_DOMAIN_UNSPECIFIED`、`CC_BY`、`CC_BY_SA`、`CC_BY_NC`、`CC_BY_NC_SA`、`CC_BY_ND`、`CC_BY_NC_ND`、`UNKNOWN`。
- `parseIaLicense(url, name)`：复用标准 CC 解析；单独识别 Public Domain Mark 1.0 与 CC0；模糊的 “public domain” 只记为 `PUBLIC_DOMAIN_UNSPECIFIED`，不能单独放行。
- `IaRightsStatus`：`VERIFIED_OPEN` / `RIGHTS_UNVERIFIED`。
- `evaluateIaRights(license, metadata)` 判定顺序：
  1. 许可缺失或无法解析 → `RIGHTS_UNVERIFIED`；
  2. 上游声明 “All rights reserved / 保留所有权利” → `RIGHTS_UNVERIFIED`；
  3. 出现唱片公司/商业 CD rip 等第三方商业录音线索且无明确作者授权 → `RIGHTS_UNVERIFIED`；
  4. 明确 78rpm 历史馆藏 + 许可已知 → `VERIFIED_OPEN`（历史馆藏例外，见第 5 节）；
  5. 作者本人发布（`creator` 与 `uploader` / `submitter` / `rightsHolder` 归一化后一致）或上游明确声明作者授权 → `VERIFIED_OPEN`；
  6. 其余仅见上游许可元数据 → `RIGHTS_UNVERIFIED`，证据文本为“仅见上游许可元数据，未核实作者本人发布或授权链”。

接入点：

- `ChinesePopCatalogApi.parseMetadata`：为每首单曲写入 `licenseInfo`、`rightsStatus`、`rightsEvidence`；`ChinesePopTrack.playable` 改为 `licenseInfo.isKnown && rightsStatus == VERIFIED_OPEN`。
- `ChineseHistoricalCatalogApi.parseMetadata`：同上，`historicalCollection` 由 `collection` 含 `78rpm` 判定。
- `OpenCollectionCatalogApi.parseMetadataInternal`（K6.9 新增两个 Provider 共用）：条目必须属于目标馆藏（`audio_music` 或 `opensource_audio`），且许可必须是 `CC0` 或 `PUBLIC_DOMAIN_MARK`；其他许可直接不进入结果；含 “copyright status unknown / all rights reserved” 文本也直接排除。
- `YiyinChinesePopProvider` / `XinghaiHistoricalProvider`：`TrackLicense.playLicense` 只读取 `playable`，许可类型展示原始解析结果；`downloadLicense` 仍恒为 `false`，下载状态仍为 `UNKNOWN`。

## 3. 行为变化（真实网络验证）

本机代理 `127.0.0.1:7897`，测试 `K68ChineseSourcesRealApiTest`：

- `yiyin-chinesepop`：搜索 `余生` 命中 1 个条目 `YuZhongping-YuSheng-2026`，解析 4 首，全部 `RIGHTS_UNVERIFIED`，证据“仅见上游许可元数据，未核实作者本人发布或授权链”，**可播放 0**。
- `xinghai-historical`：78rpm 馆藏搜索命中 9 个条目；`53196-2 张锐-光明行（一）.wav` 许可 `BY-NC-ND`，按 78rpm 历史馆藏规则仍可播放，Range 206、`audio/x-wav`、ffmpeg 10 秒解码通过。

`K69ChineseRealMetricsTest` 13 条真实查询中，`余生`、`彭羚`、`張學友`、`Live` 等解析出元数据条目，但可播放数全部为 0；没有任何现代商业录音因 `licenseurl` 被放行。

## 4. 测试

| 测试 | 用例数 | 覆盖 |
|---|---|---|
| `K69InternetArchiveSecurityAndRightsTest` | 7 | PDM 与 CC0 分开解析；商业录音无授权链保持 `RIGHTS_UNVERIFIED`；作者自发布 + CC 许可可播放；URL 安全校验 |
| `K69NewProvidersTest` | 4 | Suyin/V6 作者自发布 + PDM 可搜索、解析；CC BY 等非公有领域条目不进入两个新曲库；Suyin 下载权限被 `evaluateDownloadPermission` 拒绝；V6 仅明确公有领域可下载 |
| `K68ChinesePopAndHistoricalApiTest` | 既有回归 | 解析字段、许可过滤、非法键、429 分类 |
| `K68ChinesePrecisionAtFiveTest` | 既有回归 + 扩展 | 夹具条目均为作者自发布 + CC BY，仍可搜索，验证合法来源不被误伤 |
| `K69CommunityProviderRegistrationTest` | 5 | 注册、默认 v6、矩阵、证据边界 |

全量 `allTests` 结果见 `k6-9-test-and-build-report.zh-CN.md`（3,179 testcase，0 失败）。

## 5. 已知边界与披露

1. **78rpm 历史馆藏例外**：`xinghai-historical` 的《光明行》仍按“78rpm 馆藏 + 明确许可”放行。这是历史唱片数字化馆藏，不等同于现代商业流行；但其权利链同样依赖上游元数据，报告不把它写成“已完成版权方授权核实”。
2. **自发布判定依赖上游字段**：`creator == uploader` 只能证明上传账号与作者名一致，不能替代法律意义上的授权链审查。若上游字段可伪造，仍存在风险；后续可增加白名单馆藏/人工审计。
3. **下载许可不因播放许可放开**：所有在线来源 `downloadLicense=false` / `UNKNOWN`，唯一例外是 V6 对明确 `CC0 / Public Domain Mark` 单曲写入逐曲下载许可，且仍经统一 `evaluateDownloadPermission()`。
4. 本阶段未执行真机、模拟器、adb、设备抓包或中国大陆网络验收。

## 6. 结论

K6.8 中文流行来源“仅凭 licenseurl 即可播放”的问题已修复。现代商业录音在无法核实授权链时进入 `RIGHTS_UNVERIFIED` 隔离，不计入已授权可播放曲库；作者自发布/明确公有领域条目仍可正常搜索与解析。该整改以真实可播放数量下降为代价，属于合规要求下的正确结果，不能把 Mock 或搜索命中包装成中文曲库覆盖成功。
