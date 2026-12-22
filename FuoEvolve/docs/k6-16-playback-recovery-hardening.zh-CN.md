# K6.16 播放恢复与失败回退边界

## 1. 审计发现的真实缺陷

1. `CrossProviderPlaybackFailover.resolveWithCandidates()` 对本地文件/已下载文件也会在解析失败后触发跨来源搜索或接受预排序在线候选，违反"本地文件和下载文件不能被自动替换为在线曲目"。
2. `CrossProviderPlaybackFailure` 把 `cause.message` 拼进用户可见文案，签名 URL、Cookie、token 可能泄漏。
3. 搜索候选没有"完整曲目"门禁，30 秒试听可能被当作完整歌曲切换目标。

## 2. 修复后的行为

- 原曲 `sourceType != Provider`（本地/下载）时：只尝试原曲与同类本地候选，不触发跨来源搜索，也不接受 `preRankedCandidates` 中的在线候选；失败直接抛 `CrossProviderPlaybackFailure`。
- `CrossProviderPlaybackFailure.message` 只保留 `providerId/outcome` 尝试链；真实异常仍保留在 `cause` 供日志，不显示给用户。
- 新增 `isPreviewLike()` 保守门禁：双方都有可靠时长时，候选时长不足原曲 60% 且至少短 20 秒，视为试听/片段，不作为切换目标；版本识别仍由 `isReplacementCompatible()` 负责，同名不同录音不会切换。
- 有限重试（`PLAYBACK_MAX_CANDIDATES=8`）、健康冷却、取消原样抛出、`allowSearch=false` 不搜索等行为保持不变。
- `PlaybackSmartReplacementPolicy` 与 `PlaybackFeatureOwner` 的用户关闭全部来源语义保持 K6.15 实现，不回退默认集。

## 3. 测试证据

`CrossProviderPlaybackFailoverTest`（17 项）新增 4 项：本地曲目失败不切在线、下载曲目失败不切在线、失败文案不泄漏签名 URL/token、短试听候选不作为完整曲目；同时把原有"保留真实失败"断言改为"用户文案不回显内部异常、cause 仍保留真实原因"。

日志：`docs/evidence/k6-16/all-tests.log`。

## 4. 未做/边界

- 不模拟真实 HTTP 403/404/429/连接中断的 Android ExoPlayer 行为；本阶段用模拟 `resolve` 与 `PlaybackEngine` 覆盖边界决策。
- 真实设备持续播放、播放中网络切换、耳机断连留 K6.18。
- 不改变任何会员、登录、DRM 或付费访问控制。
