# K6.28 包 C：预检双参考码率与跨源兜底

## 双参考码率公式

实现位置：`provider/runtime/.../aggregate/StreamPreflight.kt:126` `evaluateDurationCoverage`，常量 `:184-189`。

- 硬拒参考码率 `hardFloorKbps`：
  - 非无损：`declaredBitrateKbps in 1..128` 时取诚实声明值，否则一律 `HARD_REJECT_FLOOR_KBPS = 128.0`；
  - `hardImpliedDurationMs = totalBytes * 8.0 / hardFloorKbps`，`hardCoverage = hardImpliedDurationMs / expectedDurationMs`；
  - 仅 `hardCoverage < 0.70` 置 `rejectAsPreview = true`（映射 `PreviewOnly`，不冷却后端）。
  - 无损（`isLossless && container == "flac"`）只按 1200k 参考记录，不硬拒、不判 outlier。
- 软标记参考码率 `softRefKbps = min(declaredBitrateKbps, qualityRef)`（`qualityRef` 320/192/128），
  `softCoverage = totalBytes * 8.0 / softRefKbps / expectedDurationMs`，`durationOutlier = softCoverage !in 0.85..1.20`。
- `DurationCoverageAssessment` 同时返回 `coverage`（= softCoverage，兼容旧字段）、`hardCoverage`、`impliedDurationMs`（下限口径）与 `reason`（写明“按保守 128k 下限推算可播 Xs，低于期望 Ys 的 70%”）。

### 手算自检（与代码注释一致）

| 样本 | 字节 | 期望时长 | 硬拒下限推算 | hardCoverage | 结论 |
|---|---|---|---|---|---|
| 54.5s@320k 伪装残曲 | 2,180,000 B | 215s | 2,180,000×8/128 = 136,250ms | 0.634 | **< 0.70 硬拒** |
| 30s@320k 试听 | 1,200,000 B | 240s | 75,000ms | 0.3125 | **硬拒** |
| LAME V0 平均 180kbps 完整 215s（标称 320k） | 4,837,500 B | 215s | 302,344ms | 1.41 | **不硬拒**（softCoverage≈0.563 仅可能标 outlier） |
| 215s@192k 标称 192k | ≈5,160,000 B | 215s | 322,500ms | 1.50 | 不硬拒，softCoverage≈1.0 非 outlier |

### HTTP 200 + Content-Length

`StreamPreflight` 对非 206 的 HTTP 200 使用 `Content-Length` 作为可信 `totalBytes` 送入覆盖率计算（不再因缺少 `Content-Range` 直接跳过）；集成测试 `K628PreflightCoverageTest.C2_5_HTTP200带ContentLength无ContentRange仍参与覆盖率计算` 钉住该行为。

## 测试

- `provider/runtime/src/desktopTest/.../K628PreflightCoverageTest.kt`：2.18MB@320k 对 215s 硬拒、180kbps 不误杀、192k 非 outlier、30s@192k 对 120s 硬拒、HTTP200+Content-Length、调度器 attempt 双口径输出。
- 跨源兜底透传：`KotlinProviderRepository.resolveTrackExcluding` 把 `excludedBackendKeys` 透传到聚合池 `resolveUsingAggregatePool` → `resolveDetailed` → `scheduler.resolve` 的 `disabledBackendIds`；模式 A 排除胜者换线实测见 `04-verification-report.md`。
