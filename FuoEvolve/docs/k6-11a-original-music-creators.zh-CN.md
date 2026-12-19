# K6.11-A 任务 C：原创音乐 UP 主 / 独立音乐人候选报告

## 1. 结论

本次从 30 条真实中文查询与补充搜索中，筛出并核验了 **24 位/组**具有明确原创作品标题或创作署名的 B 站账号候选。

但必须明确：

- **24 位/组全部处于“未联系”状态**。
- **播放、缓存、下载许可均为未授权**。
- 未取得任何作者书面授权、原始 FLAC/WAV 文件或明确授权的 CDN 地址。
- 这些账号只是后续洽谈名单，**不是授权曲库**，不能进入生产 Provider。
- 不得把 UP 主上传的翻唱、MV、商业唱片或平台视频自动认定为其拥有全部音乐版权。

结构化证据：`docs/evidence/k6-11a/creator-candidates.json`；逐条 `view`/`playurl` 证据：`C01-view.json` 至 `C24-playurl.json`。

## 2. 统一字段口径

下表 24 行中，以下字段统一取值，不再逐行重复：

| 字段 | 统一值 |
|---|---|
| 原始音源 | 见各行“原始音源线索”；均未取得原始 FLAC/WAV 文件 |
| 是否 Hi-Res | 否/未取得证据；24 条 `playurl` 均只有 `30216/30232/30280` AAC，`flac.audio=[]` |
| 作者身份 | 平台账号已核验：`view` API 的 `owner.name`/`owner.mid` 与搜索结果一致；真实权利人/法律身份未核实 |
| 授权意向 | 未联系 |
| App 内播放 | 未授权 |
| 缓存 | 未授权 |
| 下载 | 未授权 |
| 署名要求 | 未约定 |
| 授权期限 | 未约定 |

## 3. 候选表

| 编号 | UP 主（mid） | 原创作品 / 视频 | 类型 | 原始音源线索 | 可核实证据 |
|---|---|---|---|---|---|
| C01 | 特别厉害的祁奕翔（8299159） | 《因你而来2026》 / [BV1vKmozHE7E](https://www.bilibili.com/video/BV1vKmozHE7E) | 原创歌曲 | 未取得原始文件 | 标题明确“原创歌曲” |
| C02 | 小真111（174688320） | 《Motorbike》/《Jägermeister》 / [BV1DmUBzeES5](https://www.bilibili.com/video/BV1DmUBzeES5) | 电子/另类原创双单曲 | 简介说明两首歌的创作意图，未取得文件 | 标题明确“原创双单曲” |
| C03 | 蓝色粉刺（3546757084482037） | 《忙》 / [BV1VXUYzdEUR](https://www.bilibili.com/video/BV1VXUYzdEUR) | 洛天依原创 | 简介列出词曲/编曲/混音/调校署名 | 标题与简介均指向原创制作 |
| C04 | 鬼面P（12355462） | 《围屋》 / [BV1E4UezYEc7](https://www.bilibili.com/video/BV1E4UezYEc7) | 洛天依原创曲 | 简介列出词曲、调/视、混音署名 | 标题明确“原创曲” |
| C05 | 尘梦社official（3546773333215974） | 《直至黎明》 / [BV1hVUhzyECb](https://www.bilibili.com/video/BV1hVUhzyECb) | 洛天依原创曲 | 简介列出出品与制作署名 | 标题明确“原创曲” |
| C06 | 金鼠达不溜W（3977112） | 《心迹》 / [BV1JaUKzxEmb](https://www.bilibili.com/video/BV1JaUKzxEmb) | 洛天依原创曲 | 简介列出作曲/编曲等署名 | 标题明确“原创曲” |
| C07 | 被遗忘者的哀伤（12836485） | 《极星流浪夜》 / [BV1sZ421z7db](https://www.bilibili.com/video/BV1sZ421z7db) | 星尘/永夜原创 | 简介列出作曲/编曲等署名 | 标题明确“原创” |
| C08 | ilem（3379951） | 《普通DISCO》 / [BV1zs411S7sz](https://www.bilibili.com/video/BV1zs411S7sz) | VOCALOID 原创 | 简介称评论区有“普通音频下载”线索，未取得文件 | 标题明确“原创”；未发现 App 授权 |
| C09 | 谱凛（480714796） | 《这样这样（Dida Dida）》 / [BV1gT4y1B7KA](https://www.bilibili.com/video/BV1gT4y1B7KA) | 洛天依AI原创 | 简介称“开放授权翻唱”，非 App 播放/缓存/下载授权 | 标题明确“原创” |
| C10 | 赛亚♂sya（157056） | 《DIDADIDA》 / [BV1Z3411k7Ac](https://www.bilibili.com/video/BV1Z3411k7Ac) | 洛天依原创 | 简介列出词曲编调绘署名 | 标题明确“原创” |
| C11 | 光锚阿猫（13923484） | 《疯子》 / [BV16xnm6pEQq](https://www.bilibili.com/video/BV16xnm6pEQq) | 原创单曲 | 简介为创作自述，未取得文件 | 标题明确“原创单曲” |
| C12 | VeronicaPalafox（3747563538746329） | 《没有你》SIN TI / [BV1ERUzzUEws](https://www.bilibili.com/video/BV1ERUzzUEws) | 中文原创情歌 | 简介称中文原创情歌，未取得文件 | 标题与简介均明确原创 |
| C13 | 奈美音乐（3747564803328338） | 《时间会回答》 / [BV1nsypzhE2E](https://www.bilibili.com/video/BV1nsypzhE2E) | 治愈原创歌曲 | 简介列出歌名与词曲信息 | 标题明确“原创歌曲 MV” |
| C14 | 唱作人张鸿宇Honry（434689625） | 《未来的起点在这里》 / [BV12D4y1p7pT](https://www.bilibili.com/video/BV12D4y1p7pT) | 原创歌曲 | 未取得原始文件 | 标题明确“原创歌曲” |
| C15 | Kyle开乐（3690975197136945） | 《MONSTER》 / [BV1RMUYzdEZx](https://www.bilibili.com/video/BV1RMUYzdEZx) | 原创说唱 | 简介为创作自述，未取得文件 | 标题明确“原创说唱” |
| C16 | 木小雅Olivia（507161529） | 《南京南》 / [BV1SNYMe7EfB](https://www.bilibili.com/video/BV1SNYMe7EfB) | 原创民谣 | 简介为作品介绍，未取得文件 | 标题明确“原创音乐” |
| C17 | 合成云雀official（1940630714） | 《冰晶羽毛》 / [BV1k3UuziEpr](https://www.bilibili.com/video/BV1k3UuziEpr) | 洛天依原创/流行摇滚 | 简介称收录于专辑《生而天空》 | 标题明确“原创” |
| C18 | NTHTONE（3747562137849307） | 《独步》 / [BV136Uez9EVU](https://www.bilibili.com/video/BV136Uez9EVU) | 中式摇滚原创曲 | 简介为创作立场说明 | 标题明确“原创曲” |
| C19 | 八万春本春（403521281） | 《譬如我》 / [BV1SKsK6fEg5](https://www.bilibili.com/video/BV1SKsK6fEg5) | 洛天依原创 | 简介列出完整制作署名 | 标题明确“原创” |
| C20 | 悠月泠YY0（3632307294439536） | 《远航灯》 / [BV1CcU5zUEnE](https://www.bilibili.com/video/BV1CcU5zUEnE) | 洛天依原创 | 简介列出音乐及视频制作署名 | 标题明确“原创” |
| C21 | 一只沉鱼p（358062251） | 《落雪（remaster）》 / [BV1G9Uhz7E5C](https://www.bilibili.com/video/BV1G9Uhz7E5C) | 洛天依原创 | 简介列出词曲/编曲/混音署名 | 标题明确“原创” |
| C22 | 阿时Sylus（3546908781972276） | 《挣扎》 / [BV15UUhzDEux](https://www.bilibili.com/video/BV15UUhzDEux) | 原创曲 | 简介列出词曲署名 | 标题明确“原创曲” |
| C23 | Fr0_Official（38631128） | 《DEATH》黒皇帝 - ᾍδης / [BV1qnUuz8EJD](https://www.bilibili.com/video/BV1qnUuz8EJD) | 原创曲 | 简介明确乐曲版权归 Immaculée Sekai 所有，未经许可严禁使用 | 标题明确“原创曲”；**不可视为可授权** |
| C24 | 漆柚柚柚（570735） | 《造我（Forge Myself）》 / [BV19kyszdEJw](https://www.bilibili.com/video/BV19kyszdEJw) | 原创曲 | 简介列出作词/作曲署名 | 标题明确“原创曲” |

## 4. 风险说明

- C08 的“音频下载线索”与 C09 的“开放授权翻唱”都不是 App 流媒体/缓存/下载授权，不能扩大解释。
- C23 明确存在禁止未经许可使用的声明，优先级高于“原创曲”标题。
- 虚拟歌姬作品可能涉及词曲、编曲、调校、歌姬声库、出品方等多方权利；账号发布不等于账号单独拥有全部权利。
- 24 条候选的 `playurl` 均只返回 AAC 普通档位，没有取得 Hi-Res 母带证据。

## 5. 下一步

只有满足以下条件，候选才能转为授权曲库条目：

1. 联系到真实权利人并取得书面授权。
2. 明确区分词曲权、录音制作者权、表演者权、声库/形象权。
3. 取得原始音频文件或作者明确授权的 CDN 地址。
4. 分别确认播放、缓存、下载权限与署名要求。
5. 用 ffprobe 对实际音频数据复核编码、采样率、位深、码率与时长。

在此之前，全部候选保持“未联系/未授权”。
