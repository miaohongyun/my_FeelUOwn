# K6.7 长青中文搜索覆盖与相关性报告

日期：2026-12-18
相关代码：`InternetArchiveCatalogApi.kt`、`WikimediaCommonsCatalogApi.kt`、`IncompetechCatalogApi.kt`、`OpenMusicArchiveCatalogApi.kt`、`ChineseQuerySupport.kt`

## 1. 目标与结论

K6.7 要求“长青中文搜索优先，至少新增一个真正有中文曲目内容、可独立验证的公开来源”。本轮结论：

1. **新增了两个真正含中文内容的公开来源**：
   - **Internet Archive**（`changqing-internetarchive`）：包含 CC0 中文主题/校园民歌条目与古筝、二胡、琵琶、笛子等中国民族器乐条目；
   - **Wikimedia Commons**（`tongyi-wikimedia`）：`Category:Chinese traditional music` 下有 1901 年 Laufer 蜡筒翻录的中国戏曲/民乐历史录音（Public domain）。
2. **没有找到可合法接入、可独立验证、且覆盖主流中文流行人声完整曲目的公开来源**；不把器乐、历史录音、翻唱或 30 秒试听包装成“长青历史商业曲库替代”。
3. 上述两个来源的桌面真实网络证据**均经由本机代理**（`remote=127.0.0.1`），本机直连失败；不得表述为直连或中国大陆网络可用。

## 2. 中文查询归一化与相关性算法

`ChineseQuerySupport` 只维护一张可审计的小别名表，不引入 OCR/拼音库、不把机器翻译当事实：

| 原词 | 扩展词（保序，原词第一） |
|---|---|
| 中文 / 汉语 / 漢語 | 中文、漢語、Chinese、Mandarin |
| 普通话 / 普通話 | 普通话、普通話、Mandarin |
| 中文音乐 | 中文音乐、Chinese music、中文 音乐 |
| 音乐 / 音樂 | 音乐、音樂、music |
| 歌曲 | 歌曲、song、vocal |
| 古风 / 古風 | 古风、古風、Chinese style、gufeng |
| 古筝 / 古箏 | 古筝、古箏、guzheng、zheng |
| 二胡 | 二胡、erhu |
| 琵琶 | 琵琶、pipa |
| 笛子 | 笛子、dizi、bamboo flute |
| 中国 / 中國 | 中国、中國、China、Chinese |

- 拼音降级只对明确词条生效：晴天 / 稻香 / 青花瓷 / 夜曲 / 告白气球；未知词不臆造拼音。
- `relevanceScore`：原词或别名精确等于字段 12 分、包含 6 分；`hasCjk` 额外 +2。
- **Internet Archive 搜索约束**：
  - `mediatype:audio AND licenseurl:*`；
  - 必须命中固定中文音乐语境（`Chinese music`、`Chinese instrumental music`、`Chinese traditional music`、`Chinese folk music`、`Guzheng`、`Erhu`、`Pipa`、`Dizi`、`C-pop`、`Mandopop`）；
  - 必须命中关键词或其扩展词的标题/主题；
  - `NOT identifier:jamendo-*` 排除 Jamendo 镜像条目，避免与已有 `jamendo` Provider 重复；
  - 只展开前 8 个搜索命中条目的 `/metadata`；相关性为 0 的条目不进入结果；结果按相关性降序，最多 20 条。

## 3. 各来源中文覆盖实测

> 以下均为桌面真实网络探测结论；带“代理”标记的经本机代理（remote=127.0.0.1），不等于直连或中国大陆网络。

### 3.1 Internet Archive（代理）

- 原始宽泛查询（仅 `subject:Chinese`）噪声大：会混入普通话布道、有声书等非音乐条目，因此生产查询强制加入中文音乐语境与关键词标题/主题约束。
- 加入音乐语境与乐器词后的有效样本（代理探测）：
  - 古筝：`lpmr-liu-fang`（pipa、guzheng，Public domain mark）、`magnificat_202111`（BY-NC-SA）、`question-for-tomorrow`、`SugarPlum`（BY-NC-ND 4.0）、`bachmouth` 等；
  - 二胡：`HuqinQuartet`（BY-ND 3.0）、`troismomentsmusicaux` 等；
  - 中文/汉语词：`80s_20250916`（标题含“80s 校園民歌”，CC0）、`chinese-violin-concerto-raw-wav`（CC0）、`dni.ncaa.RS-419-AC` / `dni.ncaa.RS-418-AC`（BY-NC）等。
- 验收脚本生产查询（`古筝` 扩展词 + 中文音乐语境 + 排除 jamendo）代理返回：
  - 第一次（11:09:47）：`SugarPlum`，`http://creativecommons.org/licenses/by-nc-nd/4.0/`，重取音频 `ia601800.us.archive.org`，Range 206 `audio/mpeg`，ffmpeg 10 秒解码通过；
  - 第二次（11:26:36）：`it-is-a-very-good-idea-to-leave-a-sinking-ship`，`https://creativecommons.org/licenses/by-nc-nd/4.0/`，重取音频 `ia600709.us.archive.org`，Range 206 `audio/mpeg`，ffmpeg 10 秒解码通过。
- 评价：**有真实中文标题/中文主题条目与民族器乐，但排序噪声与许可混合（CC0、BY-NC、BY-NC-ND、BY-NC-SA 等）明显；不覆盖主流中文流行人声。**

### 3.2 Wikimedia Commons（代理）

- `Category:Chinese traditional music` 下真实音频样本：`File:Shanghainese popular song, possibly Part Three of Five, 127-127a (scy 2921-2922).mp3`，`Public domain`，pageid 94087451，`upload.wikimedia.org`，Range 206 `audio/mpeg`，ffmpeg 10 秒解码通过（11:09:47 与 opt-in 真实测试均通过；11:26:36 复跑时音频节点返回 HTTP 429，属上游临时限流）。
- 分类下多数文件是图片/视频，已按 `audio/*` MIME 过滤；文件标题多为英文，但录音内容为中国戏曲/民乐历史录音（1901 年蜡筒翻录）。
- 评价：**有真实中文历史录音内容，但元数据标题多为英文、曲目数量有限，不是现代中文流行曲库。**

### 3.3 Incompetech（本机直连）

- `pieces.json` 实测 1,443 首；中文乐器关键词（guzheng / erhu / pipa / dizi / yangqin / chinese）命中 7 首，如 `Guzheng City`、`Shenyang`（Erhu, Pipa, Yangqin, Percussion）、`Nu Flute`（Dizi）、`Ripples`、`Tea Roots`、`Cattails` 等。
- 直连验证：`Shenyang.mp3`，`51.81.48.52`，Range 206 `application/octet-stream`，ffmpeg 10 秒解码通过。
- 评价：**只有中国民族器乐，无中文人声/歌词**；Provider 标签明确写 `coverage:chinese-instruments-instrumental`，不写成中文曲库。

### 3.4 Open Music Archive（本机直连）

- 真实搜索 `blues` 返回 20 条许可明确录音，样本 `Pine Top Smith - Pinetop's Blues`（Public domain），`178.18.126.184`，Range 206 `audio/mpeg`，ffmpeg 10 秒解码通过。
- 评价：**1920 年代前后历史录音，不含中文曲目**；Provider 标签写 `coverage:public-domain-early-recordings`，不包装成中文曲库。

### 3.5 Openverse（代理）

- 匿名请求 `q=中文音乐`：本机直连失败；经本机代理返回 HTTP 200 `{"result_count":0,"results":[]}`；此前探测曾返回 HTTP 429 限流。
- 评价：**未通过验收，只注册不默认启用，不计作中文来源。**

### 3.6 既有来源中文覆盖（K6.6 结论复核）

| 来源 | 中文关键词结果 | 说明 |
|---|---|---|
| Audius（长青） | 中文歌手/部分歌名有结果，但排序噪声大；拼音 4/4 为 0 | 不覆盖历史商业曲库 |
| FMA（长青） | 中文关键词全为 0；“中国”仅少量田野录音（CC BY-NC-SA 4.0） | 本轮复核未变 |
| ccMixter（星澜） | 中文关键词几乎为空（仅 3 条，含 1 条 CC0 人声） | 本轮复核未变 |
| open.audio（元力菌） | 中文/古筝/古风均为 0 | 本轮复核未变 |
| Scott Buckley（念心） | 无中文完整曲目 | 曲目正文 CC BY 4.0 |
| OpenGameArt（全豆要） | 无中文完整曲目 | 逐作品 CC 许可 |
| Apple iTunes 试听（念心） | 可搜中文，但只有 30 秒官方试听 | 仅试听，不默认启用，不冒充完整曲目 |

## 4. 结论与阻塞

- **已满足**“至少新增一个真正有中文曲目内容、可独立验证的公开来源”：Internet Archive 与 Wikimedia Commons 均通过生产查询/解析/重取/Range 206/ffmpeg 10 秒验证（代理证据）。
- **未满足**“主流中文流行人声完整曲库”：公开合法来源中未找到可独立验证且不与既有 Provider 重复的此类曲库；长青历史商业曲库不可复用，也不做会员/付费/登录/DRM/卡密绕过。
- 后续可继续补充：更多 Commons 中文音频分类、Internet Archive 中文音乐条目清洗与许可过滤、可公开匿名检索且许可明确的开放中文音乐档案。
