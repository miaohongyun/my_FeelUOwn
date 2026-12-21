# K6.13 专项 E：原创音乐授权曲库与导入工具

> 代码：`core/model/.../AuthorizedCatalogModels.kt`、`AuthorizedCatalogImporter.kt`
> 测试：`AuthorizedCatalogImporterTest.kt`
> 名单与模板：`docs/evidence/k6-13/creators-priority-10.json`、`docs/evidence/k6-13/creator-outreach/invitation-template.zh-CN.md`

## 1. 结论（先说事实）

- **真实取得授权的原创样板曲目：0 首**；
- 优先联系名单 10 位已筛选，但全部为 `NOT_CONTACTED`、`authorized=false`、`rightsHolderVerified=false`；
- 平台账号一致不等于法律权利人已核实；
- 导入工具与测试夹具已完成并通过单元测试，**测试夹具不进入生产曲库**；
- 本阶段不宣称已拥有授权曲库。

## 2. 优先联系名单（10 位）

从 K6.12 的 30 位/组候选中筛选，优先个人/明确创作团队、原创歌曲、有持续创作记录、可经 B 站空间私信联系、无公开禁止未许可使用声明：

| 排序 | 编号 | 账号 | 代表作品 | 类型 |
|---|---|---|---|---|
| 1 | C01 | 特别厉害的祁奕翔 | 因你而来2026 | 原创歌曲 |
| 2 | C11 | 光锚阿猫 | 疯子 | 原创单曲 |
| 3 | C12 | VeronicaPalafox | 没有你 SIN TI | 中文原创情歌 |
| 4 | C13 | 奈美音乐 | 时间会回答 | 治愈原创歌曲 |
| 5 | C14 | 唱作人张鸿宇Honry | 未来的起点在这里 | 原创歌曲 |
| 6 | C15 | Kyle开乐 | MONSTER | 原创说唱 |
| 7 | C16 | 木小雅Olivia | 南京南 | 原创民谣（需核实是否已签厂牌/独家协议） |
| 8 | C25 | 罗一四Noise | 因你而来 | 原创歌曲 |
| 9 | C26 | 心之洛Sir | 我要去东莞 | 粤语原创歌 |
| 10 | C27 | 企鹅少女Cathy | Express Train | Indie R&B 原创 MV |

未列入前 10 的说明：

- C23（Fr0_Official）简介明确声明禁止未许可使用，不优先联系；
- 虚拟歌姬作品（C03/C04/C05/C06/C08/C09/C10/C17/C19/C20/C21）涉及词曲、编曲、调校、声库、形象、出品方多方权利，核实成本高，本轮不列入前 10。

结构化记录：`docs/evidence/k6-13/creators-priority-10.json`。

## 3. 作者沟通模板

正式邀请文本见 `docs/evidence/k6-13/creator-outreach/invitation-template.zh-CN.md`，覆盖：

- 词曲权、录音制品权、其他表演者、第三方声库；
- 在线播放、缓存、下载、转码、商业使用分别询问；
- 署名要求、授权期限、地域、撤回机制；
- 原始音频（FLAC/WAV 优先）与稳定 CDN 说明；
- 内部记录字段与“全部完成前保持未授权”的要求。

**执行 AI 未发送任何联系，也未虚构回复。**

## 4. 授权曲库条目模型

`AuthorizedCatalogEntry` 记录：

- 作者身份、权利链证据（`RightsChainEvidence`：词曲权、录音制品权、表演者、第三方声库、播放/缓存/下载/转码/商业许可、署名要求、地域、有效期、撤回机制）；
- 原始母带路径 `originalMasterPath` 与分发文件路径 `distributionPath` 分离；
- SHA-256、音质证据、权利绑定（`CatalogRightsBinding`）、授权文件路径与 SHA-256、署名文本、状态；
- 状态：`DRAFT`、`ACTIVE`、`SUSPENDED`、`REVOKED`、`TAKEDOWN`；
- `isTestFixture` 显式标记测试夹具。

`isProductionUsable` 必须同时满足：非测试夹具、`ACTIVE`、播放授权通过、`permissionToStream`、原始母带路径非空、授权文件路径非空、SHA-256 非空。

`AuthorizedCatalogPolicy` 分别判断 `canEnterProduction`、`canStream`、`canCache`、`canDownload`。

## 5. 导入工具（`AuthorizedCatalogImporter`）

流程：

1. 校验请求字段（条目 ID、标题、作者）；
2. 识别音频头（`AudioFileQualityParser.detect`），失败即拒绝；
3. 校验原始母带路径、授权文件路径、作者身份、在线播放许可、播放授权；
4. 计算 SHA-256，生成 `QualityEvidence`（有转码记录或无母带来源时提示，不按无损母带宣传）；
5. 生成 `AuthorizedCatalogEntry`：真实条目为 `ACTIVE`，测试夹具强制 `DRAFT`；
6. 支持 `suspendEntry`、`revokeEntry`、`takedownEntry`；
7. `toCatalogCandidate(entry)` 仅在 `AuthorizedCatalogPolicy.canStream(entry)` 时生成播放候选（providerId `authorized-original`，`AUTHORIZED_ONLINE`）；
8. `exportProductionJson(entries)` 只导出可进入生产曲库的条目，测试夹具与已下架条目被排除。

## 6. 测试夹具

`docs/evidence/k6-13/authorized-catalog/test-fixture-entry.json` 为测试夹具样本（`isTestFixture=true`、`status=DRAFT`），对应单元测试中的 42 字节 FLAC 头夹具，**不是真实作品或真实授权**。

`AuthorizedCatalogImporterTest` 覆盖：有效导入、缺失授权文件/播放许可拒绝、无法识别音频拒绝、测试夹具不进入生产曲库、暂停/撤销/下架立即失效、生产 JSON 导出与往返解析、有损音频不冒充无损。

## 7. 后续步骤（需项目负责人执行）

1. 按模板联系 10 位候选作者并记录回复；
2. 对有意向作者核实权利链（词曲/录音制品/表演者/声库）；
3. 签署授权确认文本，收集原始母带与授权文件；
4. 使用导入工具生成条目，记录 SHA-256 与音质证据；
5. 至少 3–5 首完成全部证据后方可进入生产曲库，并保持撤回/下架能力。
