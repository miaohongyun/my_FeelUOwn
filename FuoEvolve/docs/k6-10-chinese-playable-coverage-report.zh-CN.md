# K6.10 · 中文现代流行可播放曲库覆盖报告

## 1. 结论摘要

K6.10 没有恢复现代中文流行的真实可播放覆盖：17 条固定真实查询中 `rights_admitted=0`、`playable=0`、`playable_rate=0.000`。这不是测试缺失或搜索失败，而是按新权利准入规则逐曲核验后的结果——能搜到的条目无法证明作者本人发布或授权链，商业作品没有开放授权来源。

## 2. 固定测试集与真实指标

`K69ChineseRealMetricsTest` 使用固定 17 条查询，覆盖简体、繁体、粤语、普通话、拼音、歌手名、歌名、歌手+歌名、独立音乐人、翻唱、Live、伴奏：

余生、王菲、周杰伦、Faye Wong、wang fei、彭羚、張學友、青花瓷、qing hua ci、王菲 開到荼蘼、開到荼蘼、粤语、普通话、翻唱、Live、伴奏、独立音乐人。

每条查询记录 `search_hits / metadata_valid / rights_admitted / playable / playable_rate / audio_attempts / audio_ok / playback_failure_rate / source_duplicate_rate / licenses / status`。允许播放的条目才做 Range 206 真实音频请求；`audio_attempts=0` 时失败率输出 `-`，不伪造 0。

汇总（本机代理 `127.0.0.1:7897`，非直连、非大陆网络）：

| 指标 | 值 |
|---|---|
| queries | 17 |
| search_hits | 16 |
| metadata_valid | 87 |
| rights_admitted | 0 |
| playable | 0 |
| playable_rate | 0.000 |
| audio_attempts / audio_ok | 0 / 0 |
| playback_failure_rate | `-`（无音频请求） |
| source_duplicate_rate | 0.908 |

前一次记录为 `metadata_valid=101`、`source_duplicate_rate=0.931`；IA 搜索排序与命中条目会变化，最终以 `real-metrics.log` 为准。两次的权利准入通过数与可播放数都为 0。

关键逐条结果：

| 查询 | 结果 |
|---|---|
| 余生 | 1 条搜索命中、4 个文件，`RIGHTS_UNVERIFIED` 隔离，证据「仅见上游许可元数据，未核实作者本人发布或授权链」 |
| 王菲 / Faye Wong / wang fei | 各 1 条命中，元数据有效但无权利准入通过 |
| 周杰伦 / 青花瓷 / qing hua ci / 王菲 開到荼蘼 / 開到荼蘼 / 普通话 / 翻唱 / 伴奏 / 独立音乐人 | 无结果（`NO_RESULTS`） |
| 彭羚 / 張學友 / 粤语 | 命中 16 / 44 / 22 条，全部 `RIGHTS_QUARANTINED`，来源重复率 0.938 / 0.932 / 0.818（最终重跑） |
| Live | 1 条命中，权利隔离 |

王菲、彭羚、张学友、周杰伦等商业作品均明确记录为无授权来源或无结果，不伪造曲目、不把搜索命中当可播放。

## 3. Mock 与真实分离

`[MOCK] Precision@5` 由 `K68ChinesePrecisionAtFiveTest` 独立统计（7 条查询夹具 7/7），测试日志开头显式声明不混入真实指标；本报告的 17 条真实查询不读取 Mock 结果。

## 4. 内容分层

| 类别 | 本阶段状态 |
|---|---|
| 现代中文人声流行 | 真实可播放 0 |
| 历史 78rpm 唱片 | 命中但权利隔离，不能冒充现代流行 |
| 戏曲 / 民族器乐 / 纯音乐 | 由统一音乐源、玉宁熙等目标覆盖，不计入中文流行 |
| 音效素材 | 不合格，不用于填充曲库 |
| 30 秒试听片段 | 独立 Provider，不显示为完整歌曲 |

## 5. 为了恢复覆盖做过的调查

- 扫描 IA `audio_music` / `opensource_audio` 的 CC0 / PDM / CC BY 条目，按“作者本人发布 / 明确授权”复核；前 40–80 条中符合的条目多为非中文播客、语音或俄语说唱，不能冒充中文流行。
- 逐条复核 `YuZhongping-YuSheng-2026`（余忠平《余生》）、LOC jukebox 中文录音、《光明行》53196-2，均因授权链不足隔离。
- 调查 Openverse / Audius / ccMixter / Commons / Freesound / Smithsonian 等候选，结果见 `k6-10-molan-provider-report.zh-CN.md`。
- 修复 IA Elasticsearch 查询中 `licenseurl:*creativecommons.org/licenses*` 含斜杠通配符导致 `BACKEND_ERROR` 的问题，生产查询改为 `*creativecommons*`，保证真实搜索可执行；这不改变权利判定标准。

## 6. 原始证据

`docs/evidence/k6-10/real-metrics.log`（K6.10 验收脚本最终重跑）、`real-k69-chinese-metrics.log`（同测试的前一次记录）、`real-k68-chinese-sources.log`、`real-k67-providers.log`。若两次日志措辞不同，以 `real-metrics.log` 为准。

## 7. 边界

- 未用 Mock、搜索命中、历史录音、器乐或音效冒充现代中文流行；
- 未降低权利准入标准以提高可播放率；
- 未做 Android 播放器、真机、中国大陆网络验收；所有音频响应与解码均为桌面本机代理 + ffmpeg。
