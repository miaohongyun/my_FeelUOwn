# K6.14 CanonicalTrack 与 RecordingIdentity 生产级加固报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`
> 基线 HEAD：`4279c093d8aea88da01324f28b702a723a86f5d1`
> master：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未修改）

## 1. 结论

K6.14 把 K6.13 的标题派生 ID 升级为分级证据稳定 ID，并接入搜索合并与播放路由。工程实现通过测试；但没有真实授权曲库或 ISRC 全量数据可用，因此“跨来源稳定 ID”的置信度仍受来源证据质量限制，不能把临时 ID 当成永久身份。

## 2. 身份分层

明确区分四层：

1. 作品（Composition）：`cmp-*`，由归一化标题与主艺术家生成，不作为录音合并键。
2. 录音（Recording）：`rec-*`，由 ISRC、音频指纹或多来源一致证据生成。
3. 发行版本（Release）：`rel-*`，由专辑、发行日期与版本标记生成；信息不足时返回 `null`。
4. 来源平台曲目（Source Track）：`src-*`，仅用于证据不足时降级标识。

一个作品可以有多个录音；一个录音可以有多个发行版本；一个发行版本可以对应多个来源曲目。

## 3. 稳定 ID 规则

文件：`core/model/src/commonMain/kotlin/org/feeluown/mobile/StableCatalogIdentity.kt`

优先级：

1. ISRC：`rec-isrc-*`，`confidence=0.99`，`provisional=false`。
2. 音频指纹：`rec-fp-*`，`confidence=0.99`，`provisional=false`。
3. 多来源一致证据：`rec-ev-*`，`confidence<=0.89`，`provisional=true`。
4. 来源级 ID：`src-*`，`provisional=true`。

`legacyId` 保留 K6.13 标题派生 ID；`CatalogModelVersion.V1/V2` 区分旧数据与新数据；`identityProvisional` 明确禁止把不确定匹配永久化。

## 4. 迁移兼容

- `CanonicalTrack` 增加 `identityVersion`、`identityKind`、`identityConfidence`、`identityProvisional`、`legacyCanonicalId`；
- `MergedCatalogTrack` 增加相同字段以及 `compositionId`、`releaseId`；
- 旧 V1 数据反序列化后保持默认值：V1、RECORDING、0.0、provisional=true；
- `StableCatalogIdentityResolver.migrate()` 对 V1 数据重新解析；无来源候选时保留旧 ID 但标记 provisional；
- 不改变现有设置迁移、用户关闭来源、全部关闭与自定义排序语义。

## 5. 版本冲突识别

`SongVersionKind` 增加 `LANGUAGE_VARIANT`，覆盖中文版、国语版、英语版、粤语版等。原唱、翻唱、现场版、录音室版、Remaster、Remix、伴奏、不同发行版本继续作为独立版本处理。`CatalogIdentityHardeningTest` 覆盖 30 个版本冲突样本；同名、时长接近但版本冲突不会合并。

## 6. 合并性能保护

`CatalogSearchMerger` 增加保守预筛与字段缓存：ISRC、音频指纹一致时直接进入比较；时长差超过 20 秒或归一化标题不一致时跳过；缓存 `titleKey`、`durationMs`、`isrc`、`audioFingerprint`，避免每对候选重复归一化。最终实测 500 候选 × 3 轮合并耗时 3322ms。

## 7. 测试与证据

- `core/model/src/commonTest/kotlin/org/feeluown/mobile/CatalogIdentityHardeningTest.kt`
- `core/model/src/commonTest/kotlin/org/feeluown/mobile/K614ProductionIntegrationTest.kt`
- `docs/evidence/k6-14/identity-samples.json`
- `docs/evidence/k6-14/performance.json`
- `docs/evidence/k6-14/all-tests.log`

## 8. 边界

- 音频指纹字段已参与身份判定，但本阶段未接入真实音频指纹计算服务；
- 来源未提供 ISRC/指纹时，多来源一致证据仍为临时身份；
- 不同录音不能共用 ID 的规则已通过规则测试，但真实平台元数据缺失时仍可能降级为 `UNCERTAIN`，此时不合并。
