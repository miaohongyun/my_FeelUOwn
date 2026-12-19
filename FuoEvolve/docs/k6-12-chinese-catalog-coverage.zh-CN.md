# K6.12 专项 D：中文歌曲覆盖率真实调查

## 1. 测试集

建立 100 首中文歌曲测试集：`docs/evidence/k6-12/chinese-catalog-100.json`。

覆盖：

- 经典华语流行、1990s/2000s/2010s/近年歌曲；
- 男歌手、女歌手、乐队与组合；
- 大陆、香港、台湾；
- 粤语、普通话、VOCALOID；
- 民谣、摇滚、说唱、独立音乐、原创歌曲；
- 冷门歌曲与版本差异样本。

查询格式统一为“歌手 + 歌曲名”。

## 2. 测试来源与网络

每个查询对 6 个来源发出真实公开请求：

1. B 站网页搜索（非官方发现接口）；
2. Internet Archive Advanced Search；
3. Audius Search API；
4. ccMixter API；
5. Wikimedia Commons API；
6. Free Music Archive 搜索页。

网络环境：本机代理 `http://127.0.0.1:7897`，不是中国大陆直连。未使用 Cookie、Token、会员凭据。

原始响应：`docs/evidence/k6-12/query-results/`；脚本：`scripts/run-catalog-queries.py`、`scripts/summarize-catalog-queries.py`。

## 3. 指标定义

- `search_hit_rate`：可解析响应中命中数 >0 的查询比例。
- `metadata_accuracy`：Top5 结果中同时包含归一化歌手名与歌曲名的查询比例。
- `playable_rate`：授权曲库中可合法播放曲目比例。
- `full_track_playable_rate`：取得完整曲目并可持续播放的比例。
- `duplicate_rate`：Top5 命中 ID 中重复 ID 比例。
- `average_resolve_latency`：以响应文件写入时间间隔估算的平均网络+处理耗时，非专门埋点。
- `playback_failure_rate`：仅统计授权播放尝试；无授权曲目时记为不适用。

## 4. 结果

| 来源 | 可解析查询 | search_hit_rate | metadata_accuracy | duplicate_rate | 授权可播放 | 完整可播放 |
|---|---:|---:|---:|---:|---:|---:|
| B 站 | 49/100 | 100% | 95.92% | 2.45% | 0 | 0 |
| Internet Archive | 100/100 | 1% | 1% | 0% | 0 | 0 |
| Audius | 100/100 | 78% | 6% | 11.34% | 0 | 0 |
| ccMixter | 90/100 | 5.56% | 0% | 40% | 0 | 0 |
| Wikimedia Commons | 8/100 | 50% | 0% | 0% | 0 | 0 |
| Free Music Archive | 100/100 | 0% | 0% | 不适用 | 0 | 0 |

B 站 51 次查询被风控或无法解析，未计入成功率；这是限制，不是“0 命中”。

延迟估算：

- 样本数：422；
- 平均约 2,657 ms；
- 中位数约 2,168 ms；
- P95 约 6,552 ms。

证据：`latency-estimate.json`、`catalog-query-summary.json`。

## 5. 解读

### 发现能力最强的是 B 站

49 次成功查询全部命中，Top5 元数据准确率 95.92%。但 B 站网页搜索是非官方接口，且音流提取没有授权，只能作为发现入口，不能作为生产音源。

### Audius 命中多但准确性低

78% 查询有结果，但 Top5 元数据准确率仅 6%，大量结果是相关/泛化命中。Audius 的技术流可用，但中文曲目常为用户上传翻唱，版权链不明，不能计入授权曲目。

### Internet Archive / Commons / FMA 对现代中文流行几乎无效

- IA 100 条中仅 1 条命中，且无授权链；
- Commons 多为语言样本、图片、历史录音；
- FMA 中文查询 0 命中。

### ccMixter 有真实中文人声音频但不是现代流行

中文诗歌/人声可播放，但不满足“现代中文流行歌曲”目标。

## 6. 完整可播放与音质

授权完整可播放曲目：**0**。

原因：

- 没有取得主流平台授权；
- 30 位原创作者均未联系；
- Audius/B 站样本技术可播放但版权链不明；
- 公共来源的中文样本不是目标曲种或权利未核实。

音质分布（实测样本数）：

| 分类 | 数量 | 样本 |
|---|---:|---|
| LOSSLESS_VERIFIED | 0 | 无 |
| LOSSLESS_FORMAT_ONLY | 0 | 无 |
| HIGH_BITRATE_LOSSY | 4 | B 站 30232/30280、Audius 320kbps MP3 |
| STANDARD_AUDIO | 2 | B 站 30216、ccMixter 110kbps MP3 |
| UNKNOWN | 3 | IA/Commons 沿用 K6.10 证据、ccMixter FLAC 下载失败 |

详细证据：`audio-quality-evidence.json`。

## 7. 判定

**搜索发现能力：B 站强，Audius 中等，其他弱。**

**授权完整播放能力：0。**

下一个阶段不能靠继续搜索开放曲库解决中文流行覆盖，必须转向官方合作或原创授权曲库。
