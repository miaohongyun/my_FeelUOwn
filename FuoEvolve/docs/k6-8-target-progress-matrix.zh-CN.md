# K6.8 · 13 目标最新进度矩阵

## 1. 总览（与 K6.7 对比）

| 指标 | K6.7 | K6.8 | 变化 |
|---|---|---|---|
| 13 目标保留 | 13 | 13 | 不变 |
| `DEFAULT_ENABLED` 目标 | 8 | **10** | +2（星海、忆音） |
| `REGISTERED_NOT_DEFAULT` 目标 | 0 | 0 | 不变 |
| `NOT_IMPLEMENTED` 目标 | 5 | **3** | -2（墨澜、溯音、V6 仍未实现） |
| 默认启用 Provider | 15 | **17** | +2 |
| 默认搜索顺序 Provider | 17 | **19** | +2 |
| 默认配置迁移版本 | v4 | **v5** | +1 |
| `defaultEligibleIds()` / `defaultExecutableIds()` | 空 | 空 | 不变 |

代码化单一事实来源：`provider/sourceupdate/.../K68TargetProgressMatrix.kt`（复用 K6.7 阶段枚举与记录类型，只定义 K6.8 快照）。

## 2. 13 目标逐项状态

| # | 目标 ID | 名称 | 历史候选状态 | K6.8 阶段 | 默认 Provider | 独立来源 | 网络证据 |
|---|---|---|---|---|---|---|---|
| 1 | `changqing` | 长青 | STATIC_BLOCKED | DEFAULT_ENABLED | `changqing-independent`、`changqing-fma`、`changqing-internetarchive` | Audius / FMA / IA | 直连 + 代理 |
| 2 | `stellarwave` | 星澜 | STATIC_BLOCKED | DEFAULT_ENABLED | `stellarwave-independent` | ccMixter | 直连 |
| 3 | `yuanli-decompiled` | 元力菌 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `yuanli-independent` | open.audio (Funkwhale) | 直连 |
| 4 | `nianxin` | 念心 | STATIC_BLOCKED | DEFAULT_ENABLED | `nianxin-scottbuckley`（另有 `nianxin-preview` 仅试听不默认） | Scott Buckley / iTunes 试听 | 直连 |
| 5 | `qdy` | 全豆要 | STATIC_BLOCKED | DEFAULT_ENABLED | `qdy-opengameart` | OpenGameArt | 直连 |
| 6 | `yuningxi` | LX-玉宁熙 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `yuningxi-incompetech` | Incompetech | 直连 |
| 7 | `molan` | 墨澜音乐源 | STATIC_BLOCKED | **NOT_IMPLEMENTED** | 无 | 无 | 无 |
| 8 | `xinghai` | 星海音乐源 | SOURCE_NOT_FOUND | **DEFAULT_ENABLED（本阶段新增）** | `xinghai-historical` | Internet Archive 78rpm 中文历史录音 | 本机代理 |
| 9 | `suyin` | 溯音 | STATIC_BLOCKED | **NOT_IMPLEMENTED** | 无 | 无 | 无 |
| 10 | `music-downloader-v6` | 音乐下载器 V6 | STATIC_BLOCKED | **NOT_IMPLEMENTED** | 无 | 无 | 无 |
| 11 | `yiyin` | 忆音 | STATIC_NEEDS_REVIEW | **DEFAULT_ENABLED（本阶段新增）** | `yiyin-chinesepop` | Internet Archive 带 CC 许可现代中文人声流行 | 本机代理 |
| 12 | `tongyi` | 统一音乐源 | SOURCE_NOT_FOUND | DEFAULT_ENABLED | `tongyi-wikimedia` | Wikimedia Commons 中文历史音频 | 本机代理 |
| 13 | `fish-music` | Fish-Music | STATIC_BLOCKED | DEFAULT_ENABLED | `fish-music-openmusicarchive`（另有 `fish-music-openverse` 仅注册不默认） | Open Music Archive / Openverse | 直连 |

历史候选状态说明：`yuanli-decompiled`、`tongyi`、`yuningxi`、`xinghai` 为 `SOURCE_NOT_FOUND`（非 BLOCKED）；忆音为 `STATIC_NEEDS_REVIEW`；其余为 `STATIC_BLOCKED`。这些状态**未因替代实现而改变**，本阶段也未放宽任何历史准入。

## 3. 本阶段新增 2 个完整目标

- **忆音（yiyin）** → `yiyin-chinesepop`：Internet Archive 上带明确 CC 许可的现代中文人声流行歌曲（王菲、彭羚、余忠平《余生》等）。历史忆音候选仍 `STATIC_NEEDS_REVIEW`，本 Provider 是独立开放曲库替代，**不是**放行历史 `music.3e0.cn` 脚本。
- **星海（xinghai）** → `xinghai-historical`：Internet Archive 78rpm 馆藏带许可的中文历史唱片/民族器乐/戏曲（张锐《光明行》CC BY-NC-ND 4.0、LOC 中文录音 CC0 等）。历史星海仍 `SOURCE_NOT_FOUND`。

两者 ID、API、检索语境、曲库内容、许可类型均不同，不是把同一曲库换名登记；均为独立生产注册，进入默认配置 v5。

## 4. 仍未实现的 3 个目标与阻塞

| 目标 | 阻塞证据 | 下一步 |
|---|---|---|
| 墨澜 `molan` | 历史脚本 STATIC_BLOCKED（39,490 处 `_0x` + 控制流扁平化）；仓库根 MIT 不等于脚本级授权；真实域名不可枚举；已知开放曲库均被其它目标占用 | 等待无混淆可核对版本，或新的合法独立来源 |
| 溯音 `suyin` | 历史脚本 STATIC_BLOCKED（内嵌第三方 API Key，已脱敏）；无脚本级授权；公开接口需自有凭据 | 取得自有授权接口与运行时注入凭据后独立实现 |
| 音乐下载器 V6 | 历史脚本 STATIC_BLOCKED（59,199 处 `_0x` + 2 处会员绕过）；无上游来源与 LICENSE 证据 | 放弃字节复用，继续寻找合法独立来源 |

三者均**保留在矩阵中**，未创建空壳 Provider，未加入默认启用，未复用历史脚本/凭据，未绕过会员/付费/登录/DRM。

## 5. 验证分层与证据边界

- 已获取证据层级：`MOCK_TESTS`、`REAL_SEARCH`、`REAL_URL_RESOLVE`、`REAL_AUDIO_RESPONSE`、`REAL_DECODE`（本机 ffmpeg 10 秒）。
- **未**获取：`ANDROID_PLAYER`、`MAINLAND_NETWORK`。
- 新增两源网络证据为**本机代理**（`remote=127.0.0.1`），本机直连 archive.org 失败；不得写成直连或中国大陆网络可用。
- ffmpeg 本机解码不等于 Android App 播放器、真机或模拟器播放。设备与大陆网络验收统一推迟到 13 目标全部完成后的最终专项。

## 6. 默认启用与用户意图

- 新安装默认启用 17 个 Provider（含本阶段 2 个）；默认顺序 19 个（含 `lxscript`、`ytmusic` 两个 opt-in）。
- 用户显式关闭的来源在 v5 迁移中不回补；全部关闭状态升级后保持全关；自定义集合不被覆盖（见默认启用迁移报告）。
- 30 秒试听 `nianxin-preview` 与未通过验收的 `fish-music-openverse` 不默认启用、不占默认顺序。
