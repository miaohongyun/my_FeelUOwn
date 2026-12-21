# K6.15 Android 播放体验收口

本阶段不重写 ExoPlayer 播放器，只在现有生产链 `FuoPlaybackService` / `AndroidNativeAudioEngine` / `PlaybackFeatureOwner` 上修复可复现的状态与体验问题。

## 1. 已修复

| 问题 | 修复 | 位置 |
| --- | --- | --- |
| 快速切歌或 STOP 后旧的加载协程仍可能继续播放 | `ACTION_STOP` 取消并置空 `loadJob`/`preloadJob`，清空待处理请求与预加载状态，并把 `activeGeneration` 置为 `Long.MIN_VALUE` 使旧协程失效 | `FuoPlaybackService` |
| 系统控制/耳机恢复后 `playWhenReady=true` 但内部仍记录“用户暂停” | `onPlayWhenReadyChanged(true)` 清除 `pauseRequestedDuringLoad` | `FuoPlaybackService` |
| 用户暂停后，后台预加载完成把播放器重新拉起 | `preloadNext` 自动续播增加 `playWhenReady` 条件 | `FuoPlaybackService` |
| 播放计划非法、解析失败、预加载失败时把异常 message 展示给用户 | 改为中文、可行动的固定文案；`playbackErrorMessage()` 按错误类型映射，不回显错误码/URL | `FuoPlaybackService`、`AndroidNativeAudioEngine` |
| 恢复会话失败、连接播放器服务失败直接展示原始异常 | 统一走 `toUserFacingMessage()` | `AndroidNativeAudioEngine` |
| 旧版本恢复文件因缺字段被版本检查直接丢弃 | 只有 `version > CURRENT_VERSION` 才放弃，兼容旧版本缺字段 | `AndroidPlaybackResumeStore` |
| 用户关闭全部来源后智能替换可能回退默认集 | 空启用集合直接返回空集 | `PlaybackFeatureOwner` |

## 2. 审计后确认保持原样

- `ExoPlayer` + `QueueCommandPlayer` + `MediaSession` 的结构未改；通知、音频焦点、耳机断连处理未重写。
- `PlaybackStartupStateMachine` 继续负责 Ignore / RepublishRestored / Accept 决策；每秒位置刷新只在播放状态下按阈值持久化，不是每次写盘。
- `AndroidAppContainer.close()` 清理 transportControls、投屏、歌词发布器并取消 `appScope`；位置刷新协程随作用域取消结束。
- 播放队列 `AndroidPlaybackQueueStore` 与恢复会话 `AndroidPlaybackResumeStore` 共享同一 SharedPreferences，写操作在状态变化时 flush。

## 3. 仍需设备侧专项

- 真机/模拟器的 MediaSession 锁屏控制、蓝牙断连、通知栏按钮、后台被杀后恢复。
- WiFi↔移动网络切换、弱网与断网恢复、中国大陆直连网络。
- 完整曲目持续播放、队列切歌与歌词同步的端到端验证。
- 上述项目本阶段没有设备证据，不能写成“已验收”。

## 4. 证据

- 代码：`FuoPlaybackService.kt`、`AndroidNativeAudioEngine.kt`、`AndroidPlaybackResumeStore.kt`、`PlaybackFeatureOwner.kt`。
- 测试：`AndroidPlaybackResumePolicyTest`、`AndroidPlaybackRuntimeResumeTest`、`CrossProviderPlaybackFailoverTest`；日志见 `docs/evidence/k6-15/android-unit-tests.log`、`all-tests.log`。
