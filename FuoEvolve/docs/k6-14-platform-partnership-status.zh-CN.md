# K6.14 官方音乐平台合作状态报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

QQ 音乐、酷狗音乐、网易云音乐、咪咕音乐四平台均保持 `APPLICATION_PREPARED`：申请材料已准备，但未联系、未提交、无回执、无 SDK、无沙盒、无生产 Provider。不能以“准备好材料”作为获得合作机会的证据。

## 2. 状态表

| 平台 | 状态 | 已联系 | 已提交 | 回执 | SDK 就绪 | 可创建生产 Adapter |
|---|---|---:|---:|---:|---:|---:|
| QQ 音乐（TME） | APPLICATION_PREPARED | 否 | 否 | 无 | 否 | 否 |
| 酷狗音乐 | APPLICATION_PREPARED | 否 | 否 | 无 | 否 | 否 |
| 网易云音乐 | APPLICATION_PREPARED | 否 | 否 | 无 | 否 | 否 |
| 咪咕音乐 | APPLICATION_PREPARED | 否 | 否 | 无 | 否 | 否 |

## 3. 模型与适配层

新增 `OfficialPlatformPartnership.kt`：

- 状态枚举覆盖 `NOT_CONTACTED` 至 `NO_RESPONSE`；
- `canCreateProductionAdapter` 要求状态为 `SANDBOX_GRANTED` 或 `APPROVED`，且 `sdkAdapterReady=true`、回执非空；
- `UnavailableOfficialPlatformSdkAdapter` 是当前唯一允许的实现，`canCreateProductionProvider()` 恒为 false；
- `OfficialPlatformPartnershipRegistry.productionReadyPlatformIds()` 当前为空集合。

## 4. 申请材料

已有材料位于 `docs/evidence/k6-13/platform-applications/`，包括项目介绍与四平台申请草稿。材料中的主体资质、联系方式、用户规模、商业化计划等仍需项目负责人填写并实际提交。

## 5. 测试

`K614ProductionIntegrationTest` 断言四平台未联系、未提交、无回执、无 SDK，并验证即使状态为 `APPLICATION_SUBMITTED` 也不能创建生产 Adapter；只有 `SANDBOX_GRANTED` 且回执与 SDK 标志齐全才满足 Adapter 条件，但目前实现仍明确不可用。

## 6. 证据

- `core/model/src/commonMain/kotlin/org/feeluown/mobile/OfficialPlatformPartnership.kt`
- `docs/evidence/k6-14/platform-status.json`
- `docs/evidence/k6-14/all-tests.log`
