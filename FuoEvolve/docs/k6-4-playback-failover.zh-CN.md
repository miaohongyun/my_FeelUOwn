# K6.4 跨 Provider 播放候选、健康状态与有限故障切换

> 阶段：K6.4 / A1–A5
> 工作分支：`work/android-community-discovery`
> 性质：工程实现与测试报告；不改变任何社区音源的准入状态。

## 1. 交付结论

K6.4 补齐了 K6.3 标为“缺口”的两项能力：

1. 跨 Provider 播放失败自动切换；
2. Provider 健康状态、降级与冷却隔离。

实现遵循三条硬约束：

- 原曲优先，不能因为“想切换”就先去搜索别家；
- 同曲匹配必须看标题、艺术家、时长和版本门禁，不能只看标题；
- 切换必须有限、去重、可取消、尊重用户策略，失败时保留真实错误。

## 2. 新增文件

| 文件 | 职责 |
|---|---|
| `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackProviderHealth.kt` | 健康状态模型与跟踪器 |
| `feature/playback/src/commonMain/kotlin/org/feeluown/mobile/CrossProviderPlaybackFailover.kt` | 播放候选、冲突门禁、有限切换 |
| `feature/playback/src/commonTest/kotlin/org/feeluown/mobile/CrossProviderPlaybackFailoverTest.kt` | 11 类切换回归 |
| `PlaybackFeaturePorts.kt` | `PlaybackProviderHealthPort` 诊断接口 |
| `PlaybackSmartReplacementPolicy.kt` | 复用智能替换评分与门禁；工厂接收健康跟踪器 |
| `PlaybackFeatureOwner.kt` | 引擎失败后的有限重试与计数 |
| `PlaybackFeatureBinding.kt` | 应用侧绑定透传健康跟踪器 |

## 3. 健康状态

```kotlin
enum class ProviderHealthStatus {
    HEALTHY,
    DEGRADED,
    UNAVAILABLE,
    COOLDOWN,
}
```

`ProviderHealthTracker` 默认参数：

```kotlin
private const val cooldownAfterFailureMillis = 30_000L
private const val unavailableAfterFailures = 3
private const val unavailableCooldownMillis = 300_000L
```

关键行为：

- 成功 → `HEALTHY`；
- 首次失败 → `DEGRADED` 并进入 30 秒冷却；
- 累计失败达到 3 次 → `UNAVAILABLE` 并进入 5 分钟冷却；
- 冷却结束回到 `HEALTHY`；
- `usableProviderIds()` 过滤 `COOLDOWN` / `UNAVAILABLE`；
- 只保存失败类别，不保存原始错误文本，避免带签名 URL 或凭据进入状态。

实现使用 `TimeSource.Monotonic.markNow()`，不依赖 `kotlin.system.currentTimeMillis`，因此可用于 commonMain 与 KMP 目标。

## 4. 播放候选

```kotlin
enum class PlaybackCandidateOrigin {
    ORIGINAL,
    USER_SELECTED_REPLACEMENT,
    PROVIDER_SEARCH,
}
```

优先级：

1. 原始 Track；
2. 用户已选替换 Track；
3. 跨 Provider 搜索得到的候选。

`preferPreferredTracks=true` 时可显式前置用户替换，但不会绕过去重和门禁。

Provider 身份从统一模型稳定提取：

```kotlin
internal fun MusicTrack.playbackProviderId(): String =
    source.takeIf { it.isNotBlank() }
        ?: providerId?.substringBefore(':')?.takeIf { it.isNotBlank() && it != providerId }
        ?: id.substringBefore(':').takeIf { it.isNotBlank() && it != id }
        ?: ""
```

不依赖展示名，避免“显示名相同但来源不同”被误判为同来源。

## 5. 切换算法

入口：

```kotlin
suspend fun resolveWithCandidates(
    original: MusicTrack,
    preferredTracks: List<MusicTrack> = emptyList(),
    providerIds: Collection<String>,
    minScore: Double,
    allowProviderSearch: Boolean = true,
    preferPreferredTracks: Boolean = false,
): PlaybackFailoverResult
```

流程：

1. 构建 primary 候选（原曲 + 用户替换），按 Track ID 去重；
2. 逐个跳过健康不可用来源；
3. 调用 `resolve()`；
4. 成功即记录健康成功并返回；
5. primary 全部失败且 `allowProviderSearch=true` 时才搜索其他 Provider；
6. 搜索候选复用 `isReplacementCompatible()`、`replacementScore()`、`rankReplacementCandidates()`、`sortReplacementScoreTies()`；
7. 总候选数受 `maxCandidates=6` 限制；
8. 全部失败抛出 `CrossProviderPlaybackFailure`，保留 attempt 链和真实错误，不伪造播放地址。

### 5.1 为什么不先搜索

初版实现先构建全部候选并搜索，导致原曲已经能播放时仍产生跨来源请求。修正后改为“先 primary、失败后再搜索”。这既减少无谓网络请求，也避免把用户原本可播的歌曲换成另一来源。

### 5.2 同曲门禁

搜索候选必须同时满足：

- 标题相似；
- 艺术家相似或兼容；
- 时长差在阈值内；
- Live / 翻唱 / 版本差异门禁通过；
- 评分不低于 `minScore`。

测试使用明显无关的艺术家样本，确保门禁不是“标题相同就放行”。

### 5.3 取消与用户策略

- `CancellationException` 原样抛出，不被失败切换吞掉；
- `allowProviderSearch=false` 时只尝试原曲与已保存替换，尊重“跳过不可用歌曲”；
- `PlaybackFeatureOwner` 使用 `MAX_PROVIDER_FAILOVER_RETRIES = 1`，避免坏源之间无限来回切换；
- `suppressPlaybackRecovery` 时第二次失败直接反馈错误；
- 用户主动播放新曲时清除该曲重试计数。

## 6. attempt 链

```kotlin
enum class PlaybackFailoverAttemptOutcome {
    RESOLVED,
    NO_PAYLOAD,
    EXCEPTION,
    SKIPPED_HEALTH,
    SKIPPED_DUPLICATE,
    SEARCH_FAILED,
}
```

attempt 只记录 `candidateId`、`providerId`、来源类别和结果，不保存原始异常字符串。错误展示仍走原有统一失败映射，不在这里重复弹窗。

## 7. 工程接线

```kotlin
fun createPlaybackProviderPort(
    registry: ProviderRegistryRepository,
    search: ProviderSearchRepository,
    catalog: ProviderCatalogRepository,
    source: PlaybackProviderSourcePort,
    failureMessage: (Throwable, String, String?) -> String,
    health: ProviderHealthTracker = ProviderHealthTracker(),
): PlaybackProviderPort
```

`DefaultPlaybackProviderPort` 实现 `PlaybackProviderHealthPort`，内部持有健康跟踪器和 failover 调度器。`createAppPlaybackProviderPort()` 也增加 `providerHealth` 参数并透传，使 `PlaybackFeatureOwner` 能读取同一实例。

引擎失败路径：

```kotlin
recordEnginePlaybackFailure(failedTrack)
if (tryFailoverAfterEngineError(failedTrack)) return
```

失败来源先计入健康状态，下一次调度自动跳过冷却来源。

## 8. 测试覆盖（11 类）

| # | 测试点 |
|---:|---|
| 1 | 健康状态从 HEALTHY → DEGRADED → COOLDOWN → UNAVAILABLE 迁移 |
| 2 | 同曲门禁同时检查标题、艺术家、时长与 Live 版本 |
| 3 | 原曲成功时不触发搜索 |
| 4 | 原曲失败后切换到合法候选 |
| 5 | 冷却来源被跳过 |
| 6 | 搜索错误不伪造候选 |
| 7 | 重复候选不重复解析 |
| 8 | 最大候选数限制生效 |
| 9 | 取消不被吞掉 |
| 10 | 全部失败保留真实错误 |
| 11 | Skip 策略不搜索其他 Provider |

测试修复记录：

- 艺术家样本过近导致门禁用例误判，换成明显不相关的 `"Bqxz Vw"`；
- duplicate 用例改为通过 `preferredTracks` 注入重复候选，断言解析次数；
- maxCandidate 用例给候选分配不同 Provider，避免被去重吞掉。

## 9. 安全边界

- 不改变 13 个社区候选的任何准入状态；
- 不让 `STATIC_BLOCKED` 来源通过播放回退重新进入运行时；
- 只使用当前已启用的 Provider 集合；
- 不保存带签名 URL、凭据或原始错误文本的 attempt；
- 不引入无限重试、无限搜索或用户停止后的残留任务。

## 10. 未解决项

1. 真机播放中网络切换恢复仍需 K6.5 验证；
2. 健康状态目前是进程内模型，尚未持久化；
3. attempt 链尚未直接暴露给 UI，仅通过诊断接口可取；
4. 跨来源切换后的版权 / 许可提示仍依赖各 Provider 的 Track 标签准确性。

## 11. 提交记录

- 代码与主体文档提交：`c5e06b0190b5d39e6d8c6c1159661fa58ab08de6`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
