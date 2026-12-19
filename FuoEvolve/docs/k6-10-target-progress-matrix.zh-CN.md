# K6.10 · 13 个产品目标进展矩阵

代码化单一事实来源：`provider/sourceupdate/.../K610TargetProgressMatrix.kt`（阶段与证据类型复用 `K67TargetStage` / `K67Verification`，K6.10 新增 `PARTIAL`）。K6.7/K6.8/K6.9 矩阵保留为阶段快照，不回写历史。

## 1. 总览

| 阶段 | 目标数 | 目标 |
|---|---|---:|
| `DEFAULT_ENABLED` | 10 | 长青、星澜、元力菌、念心、全豆要、LX-玉宁熙、Fish-Music、统一音乐源、溯音、音乐下载器 V6 |
| `PARTIAL` | 2 | 忆音、星海音乐源 |
| `NOT_IMPLEMENTED` | 1 | 墨澜音乐源 |
| 合计 | 13 | 13 个目标一个未删、一个未改名 |

新安装默认启用 17 个 Provider（5 个基础源 + 12 个目标替代 Provider）；默认顺序 21。忆音、星海 Provider 保留注册但不在新安装默认集，默认搜索降权。

## 2. 逐目标状态

| targetId | 展示名 | Provider | 阶段 | 证据 | 说明 |
|---|---|---|---|---|---|
| `changqing` | 长青 | `changqing-independent`、`changqing-fma`、`changqing-internetarchive` | DEFAULT_ENABLED | 直连 + 代理；K6.5/K6.6/K6.7 + K6.10 | Audius/FMA 可播放；IA 中文条目按新规则隔离 |
| `stellarwave` | 星澜 | `stellarwave-independent` | DEFAULT_ENABLED | 直连；K6.5 | ccMixter 逐曲 CC，中文命中极少 |
| `yuanli-decompiled` | 元力菌 | `yuanli-independent` | DEFAULT_ENABLED | 直连；K6.5 | open.audio CC 音乐，中文关键词为 0 |
| `nianxin` | 念心 | `nianxin-scottbuckley`（+ `nianxin-preview` 只注册） | DEFAULT_ENABLED | 直连；K6.5/K6.6 | 完整曲目 CC BY 4.0；30 秒试听不冒充完整曲目 |
| `qdy` | 全豆要 | `qdy-opengameart` | DEFAULT_ENABLED | 直连；K6.6 | OpenGameArt 逐作品 CC 许可 |
| `yuningxi` | LX-玉宁熙 | `yuningxi-incompetech` | DEFAULT_ENABLED | 直连；K6.7 + K6.10 | 1443 首制作音乐，含中国民族器乐，无中文人声 |
| `fish-music` | Fish-Music | `fish-music-openmusicarchive`（+ `fish-music-openverse` 只注册） | DEFAULT_ENABLED | 直连；K6.7 + K6.10 | 历史录音，不含中文；Openverse 空结果/限流不默认 |
| `tongyi` | 统一音乐源 | `tongyi-wikimedia` | DEFAULT_ENABLED | 代理；K6.7 + K6.10 | Wikimedia Commons 中文传统音乐，Public domain |
| `suyin` | 溯音 | `suyin-audiomusic` | DEFAULT_ENABLED | 代理；K6.9 + K6.10 | `audio_music` 自发布 CC 条目，Range 206 + 解码 |
| `music-downloader-v6` | 音乐下载器 V6 | `music-downloader-v6-legal` | DEFAULT_ENABLED | 代理；K6.9 + K6.10 | `opensource_audio` CC0 逐曲下载，落盘闭环测试通过 |
| `xinghai` | 星海音乐源 | `xinghai-historical` | **PARTIAL** | 代理；搜索 + 元数据，无音频证据 | 78rpm 11 条全部隔离；真实可播放 0；不默认、搜索降权 |
| `yiyin` | 忆音 | `yiyin-chinesepop` | **PARTIAL** | 代理；搜索 + 元数据，无音频证据 | 《余生》4 文件 `RIGHTS_UNVERIFIED`；真实可播放 0；不默认、搜索降权 |
| `molan` | 墨澜音乐源 | 无 | NOT_IMPLEMENTED | 无 | 候选均需本项目凭据或内容不合格；历史脚本 BLOCKED；不创建空壳 |

## 3. 证据分层约束

- `DEFAULT_ENABLED` 记录必须含 `MOCK_TESTS`、`REAL_SEARCH`、`REAL_URL_RESOLVE`、`REAL_AUDIO_RESPONSE`、`REAL_DECODE`；
- `PARTIAL` 记录只含 `MOCK_TESTS`、`REAL_SEARCH`，明确不含真实音频响应与解码；
- 所有记录都不含 `ANDROID_PLAYER` / `MAINLAND_NETWORK`；代理证据标注为「本机代理（remote=127.0.0.1）」；
- 历史候选准入状态不因替代实现放宽：`defaultEligibleIds()` / `defaultExecutableIds()` 恒空；墨澜仍 `STATIC_BLOCKED`，忆音仍 `STATIC_NEEDS_REVIEW`。

## 4. 未完成与下一步

1. 墨澜：申请自有 Freesound / Smithsonian API Key 或找到不重复的授权音乐目录，按独立 Provider 完整验收。
2. 忆音 / 星海：补齐作者本人发布或作品与录音两层权利依据；核实前保持 PARTIAL 与降权。
3. 现代中文流行真实可播放 0：继续寻找可核实授权的创作者自发布曲目，不用 Mock、搜索命中、历史录音、器乐或音效充数。
4. 13 目标全部完成后，再做最终设备、App 播放、中国大陆 Wi-Fi/移动数据与网络切换专项。
