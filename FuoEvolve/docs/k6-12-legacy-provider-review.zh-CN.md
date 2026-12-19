# K6.12 专项 G：原 13 个目标价值重新评估

## 1. 评估原则

原 13 个目标继续保留在调查范围，但不再强制全部实现。

分级：

- **A**：核心曲库来源，值得持续投入，能真实改善中文歌曲搜索与播放。
- **B**：有局部价值，保留，但不作为中文流行核心。
- **C**：仅作为发现或补充来源。
- **D**：无实际价值或阻塞，停止继续投入。

不为达到 13/13 制造空 Provider，不把 B/C 来源重新默认提升为现代中文流行核心。

## 2. 分级结果

| 目标 | 当前 Provider | 分级 | 理由 |
|---|---|---|---|
| 长青 | `changqing-independent`、`changqing-fma`、`changqing-internetarchive` | B | Audius/FMA 有真实可播放开放音频，但中文流行覆盖弱、授权链不稳；IA 中文条目被隔离 |
| 星澜 | `stellarwave-independent` | C | ccMixter 有真实开放人声音频，但中文命中极少，非现代中文流行 |
| 元力菌 | `yuanli-independent` | C | open.audio 可播放，但中文覆盖与授权证据不足 |
| 念心 | `nianxin-scottbuckley`、`nianxin-preview` | C | 完整曲目为器乐；30 秒试听不是完整歌曲 |
| 全豆要 | `qdy-opengameart` | C | 游戏音乐/音效，不是中文流行曲库 |
| LX-玉宁熙 | `yuningxi-incompetech` | C | 民族器乐/配乐，无中文人声 |
| 墨澜 | 无 | D | 无自有 API Key、无合格独立来源，历史脚本 BLOCKED；维持 NOT_IMPLEMENTED |
| 星海 | `xinghai-historical` | C | 78rpm 历史录音权利隔离，真实可播放 0；仅历史发现价值 |
| 溯音 | `suyin-audiomusic` | B | IA `audio_music` 有可播放 PDM/CC0 样本，但搜索命中不稳定、非中文流行 |
| 音乐下载器 V6 | `music-downloader-v6-legal` | B | 下载落盘闭环与逐曲许可控制可靠，但中文曲库覆盖为 0 |
| 忆音 | `yiyin-chinesepop` | C | 现代中文流行真实可播放 0，权利隔离；仅 PARTIAL 发现价值 |
| 统一音乐源 | `tongyi-wikimedia` | C | Commons 有 Public domain 音频，中文多为语言样本/历史录音，不是现代流行 |
| Fish-Music | `fish-music-openmusicarchive`、`fish-music-openverse` | C | OpenMusicArchive 可播放但无中文；Openverse 403/异常页，不能依赖 |

汇总：A=0，B=3，C=9，D=1。

## 3. 关键判断

### 没有旧目标达到 A

没有任何一个旧目标能同时满足：

- 现代中文歌曲覆盖；
- 真实完整播放；
- 可核实授权；
- 稳定维护；
- 普通用户默认可用。

因此不能把旧目标当成已完成的产品曲库。

### B 类来源可保留但不应扩大

- 长青、溯音、V6 有真实音频或工程能力；
- 但它们解决的是开放曲库、下载闭环或技术链路，不是中文流行内容。

### C 类来源只做补充

星澜、元力菌、念心、全豆要、玉宁熙、星海、忆音、统一音乐源、Fish-Music 适合作为补充、历史或发现来源，不应占用默认搜索主位。

### D 类停止继续投入

墨澜仍缺自有 API Key 或新的不重复授权目录。历史脚本 BLOCKED，不得执行、复制或移植。

## 4. 对默认配置的影响

K6.12 不修改默认配置。

建议保持 K6.10 结论：

- 忆音、星海继续 PARTIAL、默认搜索降权；
- 墨澜继续 NOT_IMPLEMENTED；
- 零可播放来源不回补默认集；
- 不为目标数量制造新 Provider。

## 5. 结论

原 13 个目标的价值主要在工程链路与开放曲库验证，而非现代中文流行内容。后续应把资源转向官方合作与原创授权曲库，而不是继续扩充 13 个目标。
