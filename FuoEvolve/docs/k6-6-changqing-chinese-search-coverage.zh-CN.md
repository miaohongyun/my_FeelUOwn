# K6.6 长青中文搜索与覆盖率报告

> 数据来源：`build/k6-6-probe/chinese-probe.json`（2026-12-17 12:25:08 直连探测，未入库）。
> 本报告只描述公开开放曲库的实际覆盖，不声称重建长青历史商业曲库。

## 1. 测试集设计

按四类关键词探测，覆盖用户实际输入习惯：

| 类别 | 关键词 |
|---|---|
| 中文歌手 | 周杰伦、邓紫棋、林俊杰、陈奕迅、五月天 |
| 中文歌名 | 晴天、稻香、光年之外、告白气球、演员 |
| 繁体/别名 | 周杰倫 |
| 拼音 | zhou jielun、qing tian、deng ziqi、guang nian zhi wai |
| 英文歌手 | Jay Chou、G.E.M.、JJ Lin、Eason Chan |

## 2. Audius 实测结果

| 类别 | 有结果 | 说明 |
|---|---|---|
| 中文歌手 | 4/5（周杰伦、邓紫棋、林俊杰、陈奕迅各 5 条） | 命中多为翻唱/伴奏/Live 上传，排序噪声明显；五月天首屏结果与该歌手无关 |
| 中文歌名 | 5/5 返回 5 条，但相关性弱 | 《光年之外》出现 "光年之外 (MacDoctor Remix) - Joey Wee (黄绣惠)"；《晴天》《稻香》《告白气球》《演员》首屏多为无关曲目 |
| 繁体 | 周杰倫在 FMA/ccMixter/open.audio 为 0；Audius 英文 "Jay Chou" 命中 "周杰倫 Jay Chou" 艺人页 | 繁体检索不能依赖 |
| 拼音 | **4/4 全部 0 条** | Audius 无拼音→汉字映射，必须避免把"无结果"误报成"网络失败" |
| 英文歌手 | Jay Chou 5 条且相关性高；JJ Lin 5 条有 1 条 cover；G.E.M./Eason Chan 结果基本不相关 | 英文名不是可靠替代键 |

结论：Audius 对中文流行内容有**部分覆盖**，但排序与准确性不足；拼音输入完全无效。

## 3. 其它来源实测结果

| 来源 | 中文关键词（周杰伦/邓紫棋/晴天/光年之外/周杰倫） |
|---|---|
| Free Music Archive | 5/5 返回 0 条 |
| ccMixter | 5/5 返回 0 条 |
| open.audio | 5/5 返回 0 条 |
| Apple iTunes 试听 | 中文歌手可搜到官方 30 秒试听（`nianxin-preview`，不默认启用，不能算完整曲目） |

这三个开放曲库以英文/器乐/社区上传为主，中文关键词为空是内容覆盖问题，不是接口失败；生产代码把"空结果"与"网络/上游失败"分开返回。

## 4. 聚合策略与来源身份

长青目标现在由两个彼此独立的 Provider 聚合搜索：

1. `changqing-independent`：Audius API v1（`/v1/tracks/search`、`/v1/tracks/{id}`、`/v1/tracks/{id}/stream`）；
2. `changqing-fma`：Free Music Archive 公开页面（`data-track-info` JSON + 曲目页 `rel=license`）。

实现约束：

- 两者端点、解析器、许可模型与曲库完全不同，不共享接口，不是同一曲库换名；
- 搜索结果保留各自 `providerId`、`providerName`、`source-identity:audius` / `source-identity:fma`，**不伪装成 Audius、FMA 或长青历史商业曲库**；
- 播放前各自重取详情/曲目页地址，避免时效 URL 失效；
- 同曲候选执行标题、艺术家、时长与版本检查后才合并/回退；失败进入跨 Provider 回退，有限重试、去重、取消原样抛出（沿用 K6.4 `CrossProviderPlaybackFailover`）；
- 下载权限与播放权限分离：Audius 许可常为 null → `UNKNOWN`；FMA 搜索页无逐曲许可，曲目页识别 CC0 等，但项目下载授权仍未逐曲验收，`downloadLicense=false`。

## 5. 覆盖结论

- **不能**声称长青中文曲库已完整恢复；Audius 只提供部分中文上传，且排序噪声大。
- **不能**用拼音检索作为可用功能；当前探测 4/4 无结果。
- **可以**在搜索结果中如实展示两个开放曲库的来源身份与许可状态，让用户自行判断。
- 中文完整曲目的合法来源仍需继续寻找；Apple 30 秒试听只能作为独立预览能力，不得冒充完整曲目。
