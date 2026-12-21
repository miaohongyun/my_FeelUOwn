# K6.14 真实播放链路失败回退报告

> 日期：2026-12-21
> 分支：`work/android-community-discovery`

## 1. 结论

统一路由预排序候选已经进入 `CrossProviderPlaybackFailover.resolveWithCandidates()`，在生产播放链的决策层执行有限回退。全量测试中发现并修复了一个会让预排序候选无法进入候选阶段的回归。

## 2. 回退链路

用户选择歌曲 → `PlaybackSmartReplacementPolicy` 生成预排序候选 → 记录统一路由快照 → `CrossProviderPlaybackFailover` 尝试原始/首选候选 → 尝试预排序候选 → `PlaybackStartCoordinator` 启动播放并监听结果。

关键代码：

```kotlin
val searched = if (preRankedCandidates.isNotEmpty()) {
    preRankedCandidates
        .filter { candidate ->
            candidate.track.id != original.id && isReplacementCompatible(original, candidate.track)
        }
        .take(remaining)
} else {
    buildSearchCandidates(...)
}
```

## 3. 已修复回归

修复前：

```kotlin
allowProviderSearch = allowSearch && preRankedCandidates.isEmpty(),
```

这会在预排序非空时关闭整个候选阶段，导致“网易云试听不可播放 → 替换来源成功”的既有语义失效。全量测试中 `ProviderPlaylistFeatureTest.smartReplacementDoesNotBlockOnOriginalLyricsFetch` 失败，错误为 `CrossProviderPlaybackFailure: 播放候选全部失败：netease/NO_PAYLOAD`。

修复后：

```kotlin
// 统一路由已预排序时仍允许“搜索候选阶段”，但 failover 会直接使用 preRankedCandidates，
// 不会再次调用搜索；这里不能因为预排序非空而关闭整个候选阶段。
allowProviderSearch = allowSearch,
```

语义：预排序候选仍进入候选尝试阶段，但不会重复调用搜索。

## 4. 失败场景覆盖

- 解析地址失败；
- `NO_PAYLOAD`；
- 候选异常；
- Provider 健康状态不可用；
- 同名不同录音隔离；
- 地址过期最多重新解析一次；
- 最多尝试 8 个不同候选；
- 用户主动停止后不自动恢复；
- 不重复创建播放器实例；
- 旧请求序列不覆盖新播放。

## 5. 用户体验

播放失败时不向用户展示内部堆栈；无可用候选时返回明确失败信息。智能替换关闭时保持原有“跳过/失败”语义，不伪造播放成功。

## 6. 验证与边界

- `ProviderPlaylistFeatureTest` 定向通过；
- `CrossProviderPlaybackFailoverTest` 与 `UnifiedPlaybackRoutePlannerTest` 定向通过；
- 全量 `allTests` 3,491 次执行、0 失败；
- 自动化验证覆盖生产播放链决策与播放引擎调用，未做真机音频输出、设备抓包或网络切换验收；
- 没有真实授权中文歌曲参与回退，机制验证不等同于中文曲库覆盖。
