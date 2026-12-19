# K6.9 · 中文搜索指标纠偏报告

## 1. 指标口径

本报告严格区分三类指标，不互相替代：

| 指标 | 含义 | 证据 |
|---|---|---|
| Mock Precision@5 | 固定夹具下排序逻辑的相关性，只证明排序代码，不代表真实曲库覆盖 | `K68ChinesePrecisionAtFiveTest` |
| 真实搜索命中率 | 真实 Internet Archive 搜索返回的条目/元数据数量 | `K69ChineseRealMetricsTest` |
| 真实可播放命中率 | 经版权准入后 `playable=true` 的单曲数量 | `K69ChineseRealMetricsTest` + `K68ChineseSourcesRealApiTest` |

K6.8 的 7/7 Mock 夹具通过**不得**称为真实中文曲库覆盖达标。本阶段把 Mock 测试集扩展到 9 条查询，并修正“翻唱”用例阈值为 0 的问题。

## 2. Mock 测试集（仅排序逻辑）

文件：`provider/community/src/commonTest/.../K68ChinesePrecisionAtFiveTest.kt`

| # | 查询 | 类别 | 相关夹具标题 | 最低 Precision@5 |
|---|---|---|---|---|
| 1 | 王菲 | 中文歌手 | 王菲 開到荼蘼 / 王菲 當時的月亮 | 0.5 |
| 2 | Faye Wong | 英文艺名 | Faye Wong 開到荼蘼 | 0.5 |
| 3 | 彭羚 | 粤语歌手 | 彭羚 我有我天地 | 0.5 |
| 4 | 青花瓷 | 热门中文歌名+拼音别名 | 青花瓷 | 0.5 |
| 5 | 余生 | 中文歌名 | 余生 正式版 | 0.5 |
| 6 | 王菲 開到荼蘼 | 歌手+歌曲组合 | 王菲 開到荼蘼 | 0.5 |
| 7 | 開到荼蘼 | 繁体歌名 | 王菲 開到荼蘼 | 0.5 |
| 8 | wang fei | 拼音歌手名 | 王菲 開到荼蘼 | 0.5 |
| 9 | 翻唱 | 翻唱易混淆 | 開到荼蘼 翻唱 | **0.5（原为 0.0）** |

修正内容：

- 所有用例必须 `top5.isNotEmpty()`，空结果直接断言失败，不得计作有效搜索成功；
- “翻唱”最低阈值从 0.0 提高到 0.5；
- 新增繁体歌名与拼音歌手名两条用例；
- 夹具条目 `creator` 与 `uploader` 一致（作者自发布）并带 CC BY，确保版权准入整改不会误伤合法夹具。

结果：9 条查询全部通过（每条 Precision@5 = 1.0，因夹具中无关条目被相关性过滤），但这只证明排序与过滤逻辑，不能推导真实覆盖。

## 3. 真实查询记录（本机代理）

文件：`provider/community/src/desktopTest/.../K69ChineseRealMetricsTest.kt`，opt-in `FUOE_REAL_VERIFY=1`，代理 `127.0.0.1:7897`，`remote=127.0.0.1`。

原始输出（来自 `build/k6-9-acceptance/TEST-...K69ChineseRealMetricsTest.xml`）：

```text
query|category|search_hits|metadata_items|relevant|playable|licenses|status
余生|中文歌名|1|4|4|0|-|NO_VERIFIED_PLAYBACK
王菲|中文歌手|1|0|0|0|-|NO_VERIFIED_PLAYBACK
Faye Wong|英文艺名|1|0|0|0|-|NO_VERIFIED_PLAYBACK
wang fei|拼音歌手名|1|0|0|0|-|NO_VERIFIED_PLAYBACK
彭羚|粤语歌手|1|16|16|0|-|NO_VERIFIED_PLAYBACK
青花瓷|热门歌曲|0|0|0|0|-|NO_VERIFIED_PLAYBACK
qing hua ci|拼音歌名|0|0|0|0|-|NO_VERIFIED_PLAYBACK
王菲 開到荼蘼|歌手+歌曲|0|0|0|0|-|NO_VERIFIED_PLAYBACK
開到荼蘼|繁体歌名|0|0|0|0|-|NO_VERIFIED_PLAYBACK
張學友|繁体歌手|3|44|44|0|-|NO_VERIFIED_PLAYBACK
翻唱|翻唱|0|0|0|0|-|NO_VERIFIED_PLAYBACK
Live|Live|1|1|1|0|-|NO_VERIFIED_PLAYBACK
伴奏|伴奏|0|0|0|0|-|NO_VERIFIED_PLAYBACK
```

汇总：

- 13 条查询中，7 条有搜索命中（余生、王菲、Faye Wong、wang fei、彭羚、張學友、Live），6 条搜索为 0（青花瓷、qing hua ci、王菲 開到荼蘼、開到荼蘼、翻唱、伴奏）。
- 有元数据条目的查询为 4 条（余生 4、彭羚 16、張學友 44、Live 1）；王菲 / Faye Wong / wang fei 虽然搜索命中 1 条，但元数据解析后无可用条目（馆藏或权利字段被过滤）。
- **真实可播放命中：0/13**。原因不是接口失败，而是 K6.9 版权准入将现代商业录音隔离为 `RIGHTS_UNVERIFIED`。
- 许可列全部为 `-`，因为没有任何条目通过权利准入。
- 热门歌曲“青花瓷”真实搜索为 0，如实记录，未用无关结果填充。
- “翻唱”真实搜索为 0，未计作成功。
- “Live”搜索命中 1 条，但可播放 0，不能写成 Live 覆盖成功。

## 4. 与 K6.8 的对比

| 项目 | K6.8 | K6.9 |
|---|---|---|
| Mock 固定查询数 | 7 | 9 |
| Mock 翻唱阈值 | 0.0（空结果可通过） | 0.5（空结果失败） |
| 真实指标测试 | 无独立真实指标记录 | 13 条固定查询逐条记录 |
| 真实可播放现代中文流行 | 《余生》1 首（仅凭 licenseurl） | 0 首（《余生》被 `RIGHTS_UNVERIFIED` 隔离） |
| 真实可播放中文历史录音 | 《光明行》1 首（78rpm） | 仍为 1 首（78rpm 馆藏规则） |

真实可播放数下降是版权准入修复的预期结果，不得为了指标好看而恢复仅凭 `licenseurl` 放行。

## 5. 别名与查询扩展

`ChineseQuerySupport` 新增/补充可审计别名：

- 歌手：王菲 ↔ Faye Wong、彭羚 ↔ Cass Phang、张学友 ↔ 張學友 ↔ Jacky Cheung；
- 拼音反向：`wang fei` → 王菲/Faye Wong、`peng ling` → 彭羚/Cass Phang、`zhang xue you` → 张学友/張學友/Jacky Cheung、`qing hua ci` → 青花瓷、`yu sheng` → 余生；
- 语境：粤语/粵語 ↔ Cantonese/Cantopop、国语/國語 ↔ Mandarin/Mandopop、流行 ↔ Pop/Mandopop/Cantopop。

别名只用于查询扩展，返回结果的标题、艺人、来源和许可仍保留上游原始值，不改写作品身份，也不把别名当作版权或身份事实。

## 6. 结论

- Mock 9/9 通过仅代表排序逻辑，不代表真实覆盖；
- 真实搜索 7/13 有命中，真实可播放 0/13；
- 热门歌曲、翻唱、伴奏、繁体歌名等无结果均如实记录 0；
- 本阶段中文真实可播放覆盖没有提升，原因是版权准入收紧；这比伪造命中更符合产品与合规要求。
