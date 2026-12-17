# K6.6 剩余目标逐项来源调查与实现结果

> 覆盖 K6.5 中除长青/星澜/元力菌之外的 10 项目标：念心、全豆要、LX-玉宁熙、墨澜、星海、溯音、音乐下载器 V6、忆音、统一音乐源、Fish-Music。
> 本阶段把最有实现条件的 **念心** 与 **全豆要** 写入真实生产 Provider，并新增长青第二来源 FMA；其余 8 项保留目标但不创建空壳。

## 1. 实现结果（2 项）

### 1.1 念心 → Scott Buckley 开放音乐库（完整曲目）

- 来源：`https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts`，公开 WordPress REST，无鉴权；文章正文含完整 MP3 与 CC BY 4.0 链接。
- 数据结构：`id` / `link` / `title.rendered` / `content.rendered`；正文正则提取官方主机 `.mp3` 与 `creativecommons.org/licenses/by/4.0`。
- Provider：`nianxin-scottbuckley`，默认启用，展示名"念心替代 · Scott Buckley 开放曲库"，标签含 `full-track`、`source-identity:scottbuckley`。
- 验证：真实搜索 `piano` 命中 post 6057（In This Moment），按 id 重取得到新 MP3，Range 206 `audio/mpeg`，ffmpeg 解码 2s；Mock 测试覆盖字段映射、缺失许可保守化、重试、下载门禁。
- 许可：CC BY 4.0 来自曲目正文；`downloadPermissionStatus=UNKNOWN`、`downloadLicense=false`（项目下载方式授权未逐曲验收）。
- 保留：`nianxin-preview`（Apple iTunes Search API 30 秒试听）仍是独立 Provider，**不默认启用**，`downloadPermissionStatus=DENIED`、时长固定 30 秒；两者展示名与身份不同，不把试听冒充完整曲目。
- 缺口：中文流行完整曲目仍未覆盖；Android 播放器与大陆网络未验收。

### 1.2 全豆要 → OpenGameArt 公开作品页（逐作品 CC）

- 来源：`https://opengameart.org/art-search?keys=...` 与 `/content/{slug}`，公开 HTML，无鉴权。
- 数据结构：搜索页 `<a href="/content/{slug}">标题</a>`；作品页 `dcterms.title`/`dcterms.creator`、`field-name-field-art-licenses` 中的 CC 链接、`/sites/default/files/*.mp3|ogg` 完整音频。
- Provider：`qdy-opengameart`，默认启用，展示名"全豆要替代 · OpenGameArt 开放曲库"；搜索页不含许可，因此搜索结果 `licenseType=UNKNOWN`，播放前重新取作品页解析逐作品许可（CC0 / CC-BY 等）。
- 解析门禁：排除 `/styles/` 和 `audio_preview` 预览地址，优先完整 MP3，保留 URL 查询串；slug 仅允许 `[A-Za-z0-9_-]{1,120}`。
- 验证：真实搜索 `piano` 命中 `jrpg2-piano`（CC0），作品页重取，Range 206 `audio/mpeg`，ffmpeg 解码 2s；Mock 测试覆盖 FAQ/重复/slug 过滤、预览地址排除、重试、下载门禁。
- 缺口：曲库以游戏/器乐音频为主，不覆盖全豆要历史曲库；设备与大陆网络未验收。

## 2. 未实现目标（8 项，全部保留）

| 目标 | 历史状态 | 来源调查与真实证据 | 实际数据结构 | Provider 方案 | 验证结果 / 阻塞 |
|---|---|---|---|---|---|
| LX-玉宁熙 | STATIC_BLOCKED | Gitee 上游访问被拒绝，无法核对原作者/版本/脚本级授权；K6.6 探测的公开开放曲库已被其它目标占用或不可直连 | 无可用未混淆源 | 暂不实现；等待可访问未混淆版本与明确授权 | 历史脚本字符串表 + 控制流扁平化；不得反混淆复用 |
| 墨澜音乐源 | STATIC_BLOCKED | 100% 静态审计为 BLOCKED；代理下载成功不能写成大陆直连；仓库根 MIT 不等于脚本级授权 | 脚本字节存在但真实请求域名不可枚举 | 暂不实现 | 39,490 处 `_0x` + 控制流扁平化 + 疑似截断；不得复用 |
| 星海音乐源 | SOURCE_NOT_FOUND | 无原作者发布链、完整字节与脚本级授权；历史线索含卡密机制 | 无 | 暂不实现 | 禁止复现卡密；未找到可独立验证且不与既有 Provider 重复的公开接口 |
| 溯音 | STATIC_BLOCKED | 历史脚本内嵌第三方 API Key（值已脱敏）；公开接口探测需要自有凭据或直连不可达 | 无可公开调用结构 | 取得自有授权接口后独立实现 | 不得复制内嵌 Key；无脚本级授权 |
| 音乐下载器 V6 | STATIC_BLOCKED | K6.3 完整扫描 100%，59,199 处 `_0x` 与 2 处会员绕过；无上游来源与 LICENSE | 无合法可复用结构 | 放弃字节复用 | 不得反混淆；未找到不重复的合法独立接口 |
| 忆音 | STATIC_NEEDS_REVIEW | 唯一缺口为 `music.3e0.cn` 域名授权；服务端重定向与控制者未确认；仅有 musicUrl，无搜索/解析接口 | 不足以实现搜索 | 补齐域名授权与服务端控制权后评估 | K6.6 未能补齐证据，维持 NEEDS_REVIEW，不加入默认执行列表 |
| 统一音乐源 | SOURCE_NOT_FOUND | 未找到可验证原作者、版本记录与脚本字节；无可独立使用的公开 API 或授权接口 | 无 | 暂不实现 | 先补齐可核验来源，或寻找新的合法公开接口 |
| Fish-Music | STATIC_BLOCKED | 历史脚本 47,587 处 `_0x`；`@homepage` 指向客户端仓库而非音源作者仓库；无未混淆授权版本 | 无合法可复用结构 | 等待上游未混淆版本或明确授权 | 不得复用；未找到不重复的合法公开接口 |

## 3. 本轮探测过的其它公开来源（未采用）

直连（`--noproxy '*'`）不可达/受限：`archive.org`、`api.openverse.org`、`commons.wikimedia.org`、`api.deezer.com`、`soundcloud.com`、`bandcamp.com`、`audiomack.com`；`www.loc.gov` 403 Cloudflare；`api.musopen.org` 404；`freesound.org` 401；`chosic.com` 403；`pixabay.com` 403 Cloudflare；`purple-planet.com` 202；`free-stock-music.com` 404。

可直连但未采用：`incompetech.com` 的 `pieces.json` 881 KB 两次下载超时且页面依赖 JS 渲染；`soundimage.org` WP REST 可通但只有页面级信息。

**注意**：以上"不可达"指本机直连探测，不等价于中国大陆网络结论；走本机代理可通的结果不作为直连证据。

## 4. 判定口径

- 已实现 ≠ 已默认启用：本阶段 3 个新 Provider 同时满足"生产代码 + 真实搜索 + 重取 + 音频响应 + 本机解码"后才进入默认集；
- 未实现目标没有空壳 Provider、没有默认资格、没有伪造来源；
- 任一历史脚本的 BLOCKED / NEEDS_REVIEW 状态都没有因替代实现而改变；
- 没有任何一个目标被删除；13 项在 `K66TargetProgressMatrix` 中完整保留。
