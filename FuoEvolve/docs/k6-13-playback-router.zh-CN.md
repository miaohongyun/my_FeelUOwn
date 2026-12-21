# K6.13 专项 D：统一播放路由原型

> 代码：`playback/api/src/commonMain/kotlin/org/feeluown/mobile/UnifiedPlaybackRouter.kt`
> 测试：`playback/api/src/commonTest/kotlin/org/feeluown/mobile/UnifiedPlaybackRouterTest.kt`（30 个路由优先级样本 + 30 个失败回退样本）

## 1. 设计目标

在不重写现有播放器的前提下，验证统一播放路由的核心语义：

- 播放前检查来源启用、能力、完整曲目、授权、登录、会员、地域、健康、地址有效性；
- 按用户意图与来源可信层级排序，音质证据作为次级排序依据；
- 地址过期有限重试，其他失败有限回退；
- 绝不因失败切换到同名但不同录音；
- 官方外链不混入 App 内播放候选。

## 2. 输入模型

- `PlaybackRouteRequest(target: RecordingIdentity, candidates, enabledProviderIds, userPreferredCandidateKey)`
- `PlaybackRouteCandidate(candidate, isUserSelectedLocal, isUserSelectedReplacement, isOfficialPartner, loginSatisfied, membershipSatisfied, regionAllowed, addressValid, isAddressExpired)`
- `PlaybackRouteResolution(payload / failureKind / message)`
- `PlaybackRouteHealth` 接口与内存实现 `InMemoryPlaybackRouteHealth`（默认失败 1 次即标记不健康，成功即恢复）

## 3. 候选过滤

`plan(request)` 依次检查：

1. `EXTERNAL_LINK_ONLY` 信任层级 → `CAPABILITY_MISSING`；
2. 来源未启用（本地用户选择除外）→ `SOURCE_DISABLED`；
3. 录音身份不匹配（非 `SAME_RECORDING` / `LIKELY_SAME_RECORDING`）→ `VERSION_MISMATCH`；
4. 非完整曲目/试听 → `PREVIEW_NOT_FULL_TRACK`；
5. 非本地候选：未授权 → `RIGHTS_REJECTED`；缺少播放能力或完整曲目能力 → `CAPABILITY_MISSING`；需要登录/会员未满足 → `LOGIN_REQUIRED` / `MEMBERSHIP_REQUIRED`；地域不支持（非 `GLOBAL`/`CN`）→ `REGION_UNSUPPORTED`；
6. 地址无效或已过期 → `ADDRESS_EXPIRED`；
7. 来源健康状态 `UNAVAILABLE` 或健康检查不通过 → `SOURCE_UNHEALTHY`；
8. 重复候选（同来源同曲目）→ `SKIPPED_DUPLICATE`。

被排除候选记录在 `PlaybackRoutePlan.exclusions`，不会发起解析。

## 4. 优先级

排序键（`priorityRank`）：

| 优先级 | 条件 |
|---|---|
| 0 | 用户显式指定的候选（`userPreferredCandidateKey`） |
| 1 | 用户显式选择的本地版本 / `LOCAL_USER_SELECTED` |
| 2 | `AUTHORIZED_ONLINE` 已授权在线版本 |
| 3 | 用户明确选择的其他替换版本 / `USER_SELECTED_REPLACEMENT` |
| 4 | 官方合作平台 / `OFFICIAL_PARTNER` |
| 5 | 其他符合能力要求的授权来源 |

同优先级按 `qualitySortScore` 降序 → `providerOrder` → `trackId`。

## 5. 失败回退

`execute(request, resolve)`：

- 最多尝试 `maxCandidates`（默认 8）个候选，每个候选最多 `maxAttemptsPerCandidate`（默认 2）次；
- 仅 `ADDRESS_EXPIRED` 在同一候选上重试一次（重新解析地址）；其余失败立即切换下一候选；
- `resolve` 抛异常归类为 `NETWORK_FAILURE`，不中断路由；
- 成功时记录健康恢复并返回 `payload`、`selected`、尝试记录与排除记录；
- 全部失败返回用户友好文案：“没有可播放的歌曲版本” / “该版本暂未获得播放授权” / “当前版本暂时无法播放，请稍后重试”；
- 每个失败候选记入健康状态，后续请求跳过不健康来源。

## 6. 测试覆盖

`UnifiedPlaybackRouterTest`：

- 30 个路由优先级样本：本地优先、在线授权优先、用户指定替换、官方合作、其他授权、音质证据排序、用户显式指定候选；
- 30 个失败回退样本：地址过期重试后成功、地址过期两次后回退、网络失败/超时/解码失败/曲目不可用切换下一候选、来源不健康跳过、全部失败返回错误、不同录音不被尝试；
- 过滤测试：未授权、无能力、试听、需登录、需会员、地域不支持、地址无效、来源禁用、外链、重复候选。

## 7. 与现有播放链路的关系（如实说明）

- 现有 `FuoPlayerController`、`CrossProviderPlaybackFailover`、平台播放器**未修改**；
- `UnifiedPlaybackRouter` 目前是独立原型，通过 `CatalogTrackAdapter` 可从既有 `MusicTrack` 生成候选；
- **尚未**接入实际播放启动链路，因此本阶段不宣称 App 内播放已使用新路由；
- 后续接入需在播放启动协调器（`PlaybackStartCoordinator` / `CrossProviderPlaybackFailover` 边界）增加适配，且必须保留现有全关语义与失败回退行为。

## 8. 局限

- 无真实播放地址解析器接入，测试使用模拟 `resolve`；
- 健康状态为内存态，未持久化；
- 未验证 Android/iOS/Desktop 实际解码器失败分类映射。
