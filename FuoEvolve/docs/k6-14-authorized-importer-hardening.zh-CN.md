# K6.14 原创授权曲库导入器加固报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

`AuthorizedCatalogImporter` 已从“缺证据只警告”升级为“证据不完整直接拒绝”的生产准入工具。它不访问文件系统，也不生成作者联系记录或审核记录；所有证据必须由外部真实流程提供。

## 2. 审核状态

新增 `AuthorizedCatalogReviewStatus`：

- `DRAFT`
- `EVIDENCE_PENDING`
- `RIGHTS_REVIEW_REQUIRED`
- `APPROVED`
- `ACTIVE`
- `SUSPENDED`
- `REVOKED`
- `TAKEDOWN`

只有 ACTIVE + APPROVED + 文件证据验证 + 作者联系证据验证 + 审核人/时间齐全的条目才允许进入生产曲库。

## 3. 文件证据

`AuthorizedFileEvidence` 要求路径、存在性、声明 SHA-256、验证 SHA-256、验证时间和验证来源。导入器强制校验：

- 母带文件已验证且 SHA 与导入音频字节一致；
- 授权文件已验证且声明 SHA 与验证 SHA 一致；
- 授权文件路径非空；
- 原始母带路径非空。

不能仅凭路径字符串判断文件存在。

## 4. 权利链拆分

`RightsChainEvidence` 分别记录：

- 词曲著作权；
- 录音制品权；
- 表演者权；
- 第三方声库或采样许可；
- 撤权/下架机制。

生产条目上述字段任一缺失即拒绝，不再降级为警告。

## 5. 权限拆分

在线播放、缓存、下载、转码、商业使用、署名、再分发分别判断。声明允许下载但下载许可字段未全部满足时，下载入口保持关闭；非商业授权不推定为商业使用许可。

## 6. 作者联系证据

`AuthorContactRecord` 必须包含 `contactId`、作者身份、联系渠道、联系时间、回应证据路径、授权同意证据路径与验证人，且 `creatorConfirmed=true`。AI 生成的联系记录不能替代作者声明。

## 7. 状态闭环

`approveEntry()`、`rejectEntry()`、`suspendEntry()`、`revokeEntry()`、`takedownEntry()` 形成审核与下架闭环。`toCatalogCandidate()` 只接受仍可流式播放的生产条目。

## 8. 测试与边界

- `core/model/src/commonTest/kotlin/org/feeluown/mobile/AuthorizedCatalogImporterTest.kt`
- 覆盖完整证据、缺证据、SHA 不一致、伪造联系、未审核、缺许可证据、暂停/撤销/下架、有损音频不得标无损等场景；
- `docs/evidence/k6-14/authorized-import-evidence.json`
- 真实授权曲目仍为 0 首；测试夹具强制 `isTestFixture=true`、状态 DRAFT，不进入生产曲库。
