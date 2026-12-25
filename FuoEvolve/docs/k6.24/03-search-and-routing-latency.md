# K6.24-03 统一搜索、跨源合并与起播延迟治理

## 一、UI 主搜索真实调用链

`createSearchFeatureController`（`shared/src/commonMain/kotlin/org/feeluown/mobile/feature/search/SearchFeatureBindings.kt`）→ `KotlinProviderRepository.searchAll`（`shared/src/commonMain/kotlin/org/feeluown/mobile/feature/provider/KotlinProviderRepository.kt`）→ `AppSearchResultOperations.tracks/merge`。

- 三端组合根（`AndroidAppContainer.kt`、`DesktopAppHost.kt`、`IosAppHost.kt`）的 `providerIdsForSearch` 与 `providerExists` 改用同步 `ProviderRegistryRepository.availableProviderIds()`，去掉对异步 `authStates.keys` 的依赖；`authStates` 为空 Map 时仍返回完整启用源 ID。
- `KotlinProviderRepository.searchAll` 单源超时 `searchTimeoutMillis = 4_500L`（默认），超时返回 `ProviderFailure(kind = Network, technicalMessage = "search timed out")`，不拖垮整批搜索；`<=0` 关闭超时以兼容虚拟时钟 + MockEngine 的确定性测试；取消异常正常上抛。
- `AppSearchResultOperations` 改为 `internal object`，跨源合并用 `mergeLogicalSearchTracks` 与 `LibraryTrackIdentityResolver` 的 `recordingKey` 隔离 Live/伴奏/翻唱；`searchTrackPriority` 给主聚合 +30、`netease`/`qqmusic` +20、`bilibili` -30、版本标签 -40、时长 <45s -20。

## 二、起播零串行与路由门禁

- `feature/playback/.../PlaybackSmartReplacementPolicy.kt` 的 `DefaultPlaybackProviderPort.resolve`（及 `resolveExcluding`）：删除原曲解析前的跨源串行预搜索；原曲先解析，失败后由 `CrossProviderPlaybackFailover.resolveWithCandidates` 在 `supervisorScope` 内并发发现候选（`buildSearchCandidates` 有界并发、单源异常记 `SEARCH_FAILED`、不吞取消、完成后按来源顺序稳定汇总），原曲优先窗口与候选上限由 `maxCandidates` 控制。
- `feature/playback/.../UnifiedPlaybackRoutePlanner.kt`：删除 `if (ordered.isEmpty()) return Result(sourceCandidates, ...)` fail-open，改为返回 `Result(ordered, routePlan.exclusions)`；`candidateIsFullTrack` 候选级判定（已知试听源、`preview`/`trial`/`试听` tag、相对原曲时长 `< 60%` 且差值 `>20s` 的短片段）；`extractIsrc` 只接受合法 ISRC 正则，无 ISRC 保持 null。`playback/api/.../UnifiedPlaybackRouter.kt` 把 `PREVIEW_NOT_FULL_TRACK` 判定前移到版本/时长相似度之前，确保 20s 短片段明确归类为试听而非笼统 `VERSION_MISMATCH`。
- `createProductionSourceCapabilityRegistry()`：主中文聚合源声明 `canSearch/canProvideMetadata/canResolvePlayback/canProvideFullTrack/canProvideHighQuality = true`、`canProvideLicenseInfo = false`，商业源不再虚报许可信息；真实试听拦截交给候选级判定，不因保守默认值一刀切误杀完整曲目。

## 三、确定性延迟与门禁测试

- `feature/playback/src/commonTest/.../SmartReplaceLatencyTest.kt`：虚拟时钟验证原曲直解不等待慢源、`searchCalls == 0`、5 源并发窗口有明确上界。
- `feature/playback/src/commonTest/.../UnifiedPlaybackRoutePlannerGateTest.kt`：全排除返回空 `orderedTracks`、`preview` tag 与 20s 短片段排除、未注册完整曲目不误杀、无 ISRC 跨平台同曲匹配。
- `shared/src/commonTest/.../ChineseSearchMergeTest.kt`、`KotlinProviderSearchTimeoutTest.kt`（真实时钟 + MockEngine）、`ProviderSessionStartupSearchTest.kt`。

真实网络解析耗时 P50/P95 见 `05-real-network-chinese-corpus.md`（与虚拟时钟测试严格区分）。
