# K6.13 专项 C：录音版本识别与中文文本归一化

> 代码：`core/model/src/commonMain/kotlin/org/feeluown/mobile/RecordingIdentity.kt`、`SongVersionMatch.kt`
> 测试：`RecordingIdentityMatcherTest.kt`（50 个样本）

## 1. 归一化

`CatalogTextNormalizer` 提供：

- 全角 ASCII 转半角、表意空格转普通空格；
- 最小确定性繁简映射（`葉→叶`、`專→专`、`輯→辑`、`蕭→萧`、`愛→爱` 等常见曲库用字，明确不宣称完整 OpenCC）；
- 去标点、统一小写、压缩空白；
- 标题去尾部版本标记与 `feat./ft./featuring` 片段；
- 艺术家取主艺术家（按 `/ , & ; 、 ·` 拆分，去 `feat` 后缀）。

**约束**：归一化只用于匹配与去重，展示始终保留原始标题/艺术家（`MergedCatalogTrack.title` 来自代表来源原始值）。

## 2. 版本标记

复用 `SongVersionMatcher.kindsOf(title, album)` 识别：`LIVE`、`COVER`、`REMIX`、`INSTRUMENTAL`、`ACOUSTIC`、`DEMO`、`KARAOKE`、`SOLO`、`SPEED_CHANGED`、`REMASTER`。拉丁标记按整词匹配（避免 `delivery` 命中 `live`），中文按子串匹配。

## 3. 匹配算法与阈值

`RecordingIdentityMatcher.compare(left, right)` 顺序：

1. **版本冲突**：两边版本集合都非空且不相等 → `DIFFERENT_RECORDING`（0.0）；仅一边有版本标记 → `UNCERTAIN`（0.35）；两边版本一致且非空 → 证据 `version_equal`。
2. **ISRC**：两边都有 ISRC 时，相同 → `SAME_RECORDING`（0.99），不同 → `UNCERTAIN`（0.25），不再看其他字段。
3. **音频指纹**：两边都有指纹时，相同 → `SAME_RECORDING`（0.99），不同 → `DIFFERENT_RECORDING`（0.05）。
4. **标题**：归一化标题缺失 → `UNCERTAIN`；相似度 < 0.90 → `DIFFERENT_RECORDING`。
5. **艺术家**：缺失 → `UNCERTAIN`（0.42）；相似度 < 0.60 → `DIFFERENT_RECORDING`。
6. **综合评分**：`0.35×标题 + 0.25×艺术家 + 0.15×专辑一致（0.80 以上 0.08）+ 0.15×时长差≤2s（≤8s 为 0.08）+ 0.05×同年发行 + 0.05×版本一致`。
7. **状态**：`score ≥ 0.90 且 title ≥ 0.98 且 artist ≥ 0.80` → `SAME_RECORDING`；`score ≥ 0.80` → `LIKELY_SAME_RECORDING`；`score ≥ 0.55` → `UNCERTAIN`；否则 `DIFFERENT_RECORDING`。
8. **时长冲突**：时长差 > 20 秒 → `UNCERTAIN`（置信度上限 0.5）。

**明确禁止仅凭同名合并**：同名但艺术家不匹配返回 `DIFFERENT_RECORDING`；同名且艺术家缺失返回 `UNCERTAIN`，不会进入合并。

## 4. 覆盖的 50 个测试样本

`RecordingIdentityMatcherTest` 覆盖：

- 原唱 vs 原唱（简繁、全半角、标点差异）→ 同录音；
- 原唱 vs 翻唱（版本标记、不同艺术家、不同专辑）→ 不同录音；
- 录音室版 vs 现场版 → 不同录音；
- 原版 vs Remaster → 不同录音；
- 伴奏/Remix/Acoustic/Demo/Karaoke/变速 → 独立版本；
- ISRC 相同/冲突；
- 音频指纹相同/冲突；
- 时长差 2s/8s/20s+ 边界；
- 同名不同艺术家 → 不合并；
- 艺术家缺失 → 不确定。

## 5. 局限

- 繁简映射为最小确定性集合，未覆盖全部繁体字；
- 音频指纹字段已建模但本阶段未接入真实指纹计算，仅有测试夹具；
- ISRC 依赖来源提供，当前曲库多数来源不提供 ISRC；
- 时长缺失时同专辑同名最高分约 0.75（`UNCERTAIN`），不会自动合并——这是保守选择，也意味着本地文件缺少时长时无法匹配在线版本。
