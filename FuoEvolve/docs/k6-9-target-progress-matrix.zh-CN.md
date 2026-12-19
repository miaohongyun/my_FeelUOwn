# K6.9 · 13 目标最新进度矩阵

## 1. 总览（与 K6.8 对比）

| 指标 | K6.8 | K6.9 | 变化 |
|---|---|---|---|
| 13 目标保留 | 13 | 13 | 不变 |
| `DEFAULT_ENABLED` 目标 | 10 | **12** | +2（溯音、V6） |
| `REGISTERED_NOT_DEFAULT` 目标 | 0 | 0 | 不变 |
| `NOT_IMPLEMENTED` 目标 | 3 | **1** | -2（仅剩墨澜） |
| 默认启用 Provider | 17 | **19** | +2 |
| 默认搜索顺序 Provider | 19 | **21** | +2 |
| 默认配置迁移版本 | v5 | **v6** | +1 |
| `defaultEligibleIds()` / `defaultExecutableIds()` | 空 | 空 | 不变 |

代码化单一事实来源：`provider/sourceupdate/.../K69TargetProgressMatrix.kt`（复用 K6.7 阶段枚举与记录类型，只定义 K6.9 快照）。

## 2. 13 目标逐项状态

| # | 目标 ID | 名称 | 历史候选状态 | K6.9 阶段 | 默认 Provider | 独立来源 | 网络证据 |
|---|---|---|---|---|---|---|---|
| 1 | `changqing` | 长青 | STATIC_BLOCKED | DEFAULT_ENABLED | `changqing-independent`、`changqing-fma`、`changqing-internetarchive` | Audius / FMA / IA | 直连 + 代理（K6.5-K6.7） |
| 2 | `stellarwave` | 星澜 | STATIC_BLOCKED | DEFAULT_ENABLED | `stellarwave-independent` | ccMixter | 直连（K6.5） |
| 3 | `yuanli-decompiled` | 元力菌 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `yuanli-independent` | open.audio (Funkwhale) | 直连（K6.5） |
| 4 | `nianxin` | 念心 | STATIC_BLOCKED | DEFAULT_ENABLED | `nianxin-scottbuckley`（`nianxin-preview` 仅试听不默认） | Scott Buckley / iTunes 试听 | 直连（K6.6） |
| 5 | `qdy` | 全豆要 | STATIC_BLOCKED | DEFAULT_ENABLED | `qdy-opengameart` | OpenGameArt | 直连（K6.6） |
| 6 | `yuningxi` | LX-玉宁熙 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `yuningxi-incompetech` | Incompetech | 本机直连（K6.7） |
| 7 | `molan` | 墨澜音乐源 | STATIC_BLOCKED | **NOT_IMPLEMENTED** | 无 | 无 | 无 |
| 8 | `xinghai` | 星海音乐源 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `xinghai-historical` | Internet Archive 78rpm 中文历史录音 | 本机代理（K6.8/K6.9 复验） |
| 9 | `suyin` | 溯音 | STATIC_BLOCKED | **DEFAULT_ENABLED（本阶段新增）** | `suyin-audiomusic` | Internet Archive `audio_music` 公有领域馆藏 | 本机代理（K6.9 真实搜索/解析/Range/解码） |
| 10 | `music-downloader-v6` | 音乐下载器 V6 | STATIC_BLOCKED | **DEFAULT_ENABLED（本阶段新增）** | `music-downloader-v6-legal` | Internet Archive `opensource_audio` 公有领域逐曲下载 | 本机代理（K6.9 真实搜索/解析/Range/解码） |
| 11 | `yiyin` | 忆音 | STATIC_NEEDS_REVIEW | DEFAULT_ENABLED | `yiyin-chinesepop` | Internet Archive 中文流行（K6.9 版权隔离后真实可播放 0） | 本机代理（K6.8/K6.9 复验） |
| 12 | `tongyi` | 统一音乐源 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `tongyi-wikimedia` | Wikimedia Commons 中文历史音频 | 本机代理（K6.7） |
| 13 | `fish-music` | Fish-Music | STATIC_BLOCKED | DEFAULT_ENABLED | `fish-music-openmusicarchive`（`fish-music-openverse` 仅注册不默认） | Open Music Archive / Openverse | 直连（K6.7） |

历史候选状态未因替代实现而改变，本阶段未放宽任何历史准入。

## 3. 本阶段新增 2 个完整目标

- **溯音（suyin）** → `suyin-audiomusic`：Internet Archive `audio_music` 馆藏中明确 Public Domain Mark / CC0 的音频；独立 ID、API、Factory、检索式、来源标签；只开放播放，不开放下载；不复用历史脚本或第三方 Key。
- **音乐下载器 V6（music-downloader-v6）** → `music-downloader-v6-legal`：Internet Archive `opensource_audio` 馆藏中明确 PDM / CC0 的单曲；独立实现合法下载能力，逐曲判断，统一走 `evaluateDownloadPermission()`；不复用历史 V6 混淆脚本字节，不绕过会员/付费/登录/DRM。

两者均完成真实搜索、元数据重取、Range 206 与本机 ffmpeg 10 秒解码（本机代理，非大陆直连），并进入默认配置 v6。

## 4. 仍未实现的 1 个目标与阻塞

| 目标 | 阻塞证据 | 下一步 |
|---|---|---|
| 墨澜 `molan` | 历史脚本 STATIC_BLOCKED；Freesound 需自有 API Key 且是音效素材库；Library of Congress 样本音频 `rights_restricted=true`；Smithsonian 需 Key 且媒体级授权未核实；Openverse 遇 429/额度耗尽；其他开放曲库与既有 Provider 重复 | 申请自有 Key 并核实逐曲许可，或找到不重复的授权音乐目录后再实现完整 Provider |

墨澜保留在矩阵中，未创建空壳，未加入默认启用，未复用历史脚本/凭据。

## 5. 验证分层与证据边界

- 已获取：`MOCK_TESTS`、`REAL_SEARCH`、`REAL_URL_RESOLVE`、`REAL_AUDIO_RESPONSE`、`REAL_DECODE`（本机 ffmpeg 10 秒）。
- **未**获取：`ANDROID_PLAYER`、`MAINLAND_NETWORK`。
- K6.9 新增/复验的真实网络证据均为**本机代理**（`remote=127.0.0.1`），不是直连或中国大陆网络。
- 本机 ffmpeg 解码不等于 Android App 播放器、真机或模拟器播放。设备与大陆网络验收统一推迟到 13 目标全部完成后的最终专项。

## 6. 默认启用与用户意图

- 新安装默认启用 19 个 Provider（含本阶段 2 个）；默认顺序 21 个（含 `lxscript`、`ytmusic` 两个 opt-in）。
- 用户显式关闭的来源在 v6 迁移中不回补；全部关闭状态升级后保持全关；自定义集合不被覆盖。
- `nianxin-preview`、`fish-music-openverse` 不默认启用、不占默认顺序。

## 7. 结论

13 目标全部保留，12 个达到 `DEFAULT_ENABLED`，仅墨澜保留 `NOT_IMPLEMENTED` 并有具体阻塞证据。中文现代流行真实可播放覆盖因版权准入整改为 0，已如实记录；不能用 Provider 数量或 Mock 指标替代真实覆盖与设备验收。
