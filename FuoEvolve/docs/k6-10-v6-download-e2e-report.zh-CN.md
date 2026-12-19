# K6.10 · 音乐下载器 V6 真实下载落盘验收报告

## 1. 范围

K6.10 把 V6 的合法下载能力从“权限模型 + 网络响应”推进到“桌面真实文件闭环”。实现位于 `shared/src/desktopMain/.../DesktopDownloadRepository.kt`，测试位于 `DesktopDownloadRepositoryTest`。验收使用本地 HTTP 服务器生成可控音频响应，不依赖外网；真实网络侧另用 IA 条目验证解析、Range 206 与解码，两者证据分开记录。

## 2. 权限门禁

- 下载入口仍以 `evaluateDownloadPermission(track)` 为唯一权威判断，要求 `downloadLicense && personalCopyAllowed && platformDownloadAllowed && statusOk && conditionalOk`；UNKNOWN / DENIED 直接拒绝。
- V6 Provider 的 `downloadAllowed` 改为 `rights.status == VERIFIED_OPEN && iaPersonalDownloadAllowed(license, basis)`；PDM 必须取得两层公有领域依据，CC0 需作者/权利人放弃声明，CC BY 需自发布或明确授权并保留署名。
- `downloadPermissionStatus` 使用 `iaDownloadPermissionStatus(license, basis)`：BY-NC / BY-ND 为 `CONDITIONAL_NONCOMMERCIAL`，UNKNOWN 拒绝。
- 播放地址不能绕开下载权限：即使传入 `PlaybackPayload`，权限不足的曲目也不会进入下载队列，`resolvePayload` 不被调用。

## 3. 落盘与校验

`runTask()` 流程：

1. `writePayload()` 流式写入 `.part` 文件，记录字节数、`Content-Length`、Content-Type、SHA-256（流式 `MessageDigest`；续传时对整文件重算）；
2. `validateDownloadedMedia()` 校验：文件存在、非空、实际长度与记录一致、与 `Content-Length` 一致、MIME 匹配音频/二进制、扩展名在 `mp3/ogg/oga/m4a/wav/flac/aac/opus` 内、SHA-256 非空、`desktopDownloadedMediaValidationFailure()` 可解码；
3. 校验通过后 `moveReplacing()` 原子替换为最终文件；
4. `writeDownloadMetadata()` 写入同名 `.meta.json`，保存 trackId、标题、作者、专辑、来源、Provider ID/名称、原始文件名、下载 URL、下载时间、字节数、Content-Length、MIME、扩展名、SHA-256、续传起点、许可类型/URL/署名/来源/核验时间、下载权限状态与证据；
5. 失败 `catch` 删除 `.part` 与续传元数据；`deleteTask()` 先 `job.cancel()` + `connection.disconnect()` + `job.join()`，再删除 `.part`、音频文件和 `.meta.json`，避免取消后残留损坏文件。

## 4. 测试覆盖

`DesktopDownloadRepositoryTest` 14 项全部通过，其中 K6.10 新增 7 项：

| 测试 | 覆盖 |
|---|---|
| `k610AllowedDownloadWritesAudioMetadataAndVerifiesSha256` | 允许下载 → 文件存在、长度、SHA-256、`.meta.json` 来源/作者/许可/原始文件名/时间完整；删除任务后清理 |
| `k610UnknownOrIncompleteLicenseNeverEnqueuesEvenWithPlaybackPayload` | UNKNOWN 和字段缺失的 CC BY 均不建任务、不解析播放地址 |
| `k610ValidationFailureCleansPartFileAndMarksFailed` | 注入校验失败 → 任务 Failed，`.part` 与最终文件不残留 |
| `k610NetworkInterruptionCleansPartFileAndMarksFailed` | 本地服务器声明 100000 字节只发 100 字节后断开 → Failed 且清理 |
| `k610UserCancelLeavesNoPartialOrCorruptFinalFile` | 慢速服务器下取消 → 任务消失、`.part` 与最终文件不残留 |
| `k610DuplicateDownloadDoesNotReResolveOrDuplicateTask` | 已完成曲目重复下载不重复解析、不重复任务 |
| `k610SameDisplayNameTracksUseDistinctFilesWithoutOverwrite` | 同显示名不同 ID 的两首歌各自落盘、元数据独立、不互相覆盖 |

既有测试 `k5dRepositoryDirectCallWithoutLicenseIsBlocked`、`k5dExplicitDeniedNeverEnqueues` 继续覆盖 UNKNOWN / DENIED 拒绝。

## 5. 真实网络证据（与本地落盘测试分开）

本机代理 `127.0.0.1:7897`（`remote=127.0.0.1`），非直连、非大陆网络：

- V6 前次抽样选中 `gaane-sune-ansune-gajendra-khanna-presents-pop-style-songs-6f-normalised`：CC0、`CC0_DEDICATION`、`VERIFIED_OPEN`；
- V6 最终重跑选中 `retro-evolucion-15-programa-temapada-11`：CC BY-NC-ND、`AUTHOR_SELF_PUBLISHED`、`VERIFIED_OPEN`，下载状态为 `CONDITIONAL_NONCOMMERCIAL`（保留署名、非商业、禁止演绎）；两次均 `resolve host=archive.org`、Range 206 `audio/mpeg` 16 字节、ffmpeg 10 秒通过；
- 该真实网络测试验证的是逐曲权利证据、URL 重取、音频响应与解码；真实文件落盘闭环由本地 HTTP 服务器测试完成，不把两者混写成“从 IA 真实下载文件已验收”。

原始日志：`docs/evidence/k6-10/real-k69-new-providers.log`（前次抽样）、`docs/evidence/k6-10/real-k69-new.xml`（最终重跑输出）。

## 6. 边界与未解决项

- 未执行 Android 端下载落盘与设备文件系统验收；
- 未从真实 IA 网络下载完整文件并落盘（仅 16 字节 Range 响应 + 解码）；
- 下载许可仍逐曲判断，不把“可播放”推导为“可下载”，不绕过会员/付费/DRM。
