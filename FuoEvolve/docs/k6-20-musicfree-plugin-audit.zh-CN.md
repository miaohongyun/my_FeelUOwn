# K6.20-C MusicFree 插件生态审计

- 日期：2026-12-23
- 审计对象：`https://github.com/maotoumao/MusicFreePlugins`（克隆于本机临时目录，不入库）
  - 提交：`3fa57cf37c100f32ca96e9199c6b008e79db28c1`（2025-11-02 21:37:34 +0800）
  - 许可证：GPL-3.0（仓库根 `LICENSE`）
  - 插件清单：`plugins.json` 12 个 + `plugins/airsonic`（共 13 个插件目录）
- 方法：静态阅读每个插件的 `index.ts`（能力函数、网络主机、凭据/配置项、是否返回真实媒体源）+ 对照 FuoEvolve 既有 `provider/musicfree`（Audiomack 单一试点）与公开条款。
- 原始记录：`docs/evidence/k6-20/musicfree-plugin-inventory.json`（已脱敏）。
- 约束：不因插件能搜索就认定能播放；不因插件能播放就认定有合法授权；不自动提取 B 站/YouTube 等视频平台音频作为通用播放源。

## 1. 仓库自身声明（readme.md 原文要点）

1. 「本仓库的插件只是示例，来自于网络公开的接口，**并过滤掉所有 VIP/收费/试听歌曲**。仅供学习参考使用，请不要用于任何商业用途，合理合法使用。」
2. 「**收到了告知函，因此本示例插件仓库不再提供国内音乐厂商的源。**」

→ 仓库已主动移除网易云/QQ/酷我/酷狗/咪咕等国内音乐厂商源；现存插件不包含可直接覆盖「现代中文流行」的合法完整曲目来源。GPL-3.0 只约束插件代码本身，不等于插件调用的第三方服务授权。

## 2. 13 个插件逐个审计

| 插件 | 能力函数 | 主要网络主机 | 凭据/配置 | 中文现代流行覆盖 | 完整播放 | 条款/风险 | 与既有来源关系 | 处置 |
|---|---|---|---|---|---|---|---|---|
| audiomack | searchMusic / getMediaSource / getAlbumInfo / getArtistWorks / getTopLists 等 | `api.audiomack.com`、`assets.audiomack.com`、`audiomack.com` | 无 | 极低（欧美独立/说唱为主，非中文流行） | 是（官方公开 API 返回媒体源） | 公开 API，条款需遵守 | **已存在于 FuoEvolve `provider/musicfree`（Audiomack 单一试点）** | 保持现状，不重复接入、不计入中文覆盖 |
| bilibili | searchMusic / getMediaSource / getAlbumInfo / getArtistWorks / searchAlbum / searchArtist | `api.bilibili.com`、`search.bilibili.com`、`www.bilibili.com`、`xy60x29x234x168xy.mcdn.bilivideo.cn` 等 | 无（部分接口需 WBI 签名） | 中（用户上传翻唱/搬运/官方 MV，非授权完整曲库） | 插件含 `getMediaSource` 会解析视频音频流 | **K6.20 明确禁止将 B 站视频音频自动提取为通用播放源**；B 站仅保留为发现/官方播放器跳转（D 类） | FuoEvolve 已有 `provider/bilibili`（官方只读发现/跳转） | **不接入该插件**；维持 D 类官方跳转 |
| kuaishou | searchMusic / getMediaSource | `www.kuaishou.com` | 依赖网页 Cookie/签名 | 中低（短视频 BGM/片段，非完整曲目） | 名义可返回视频/音频地址，多为短视频片段 | 短视频平台内容授权不明，接口为网页私有接口 | 无 | 不接入（C/E 类，无法证明完整曲目与授权） |
| maoerfm（猫耳 FM） | searchMusic / searchAlbum / getAlbumInfo / getMediaSource | `m.missevan.com`、`www.missevan.com` | 无（公开接口） | 低（广播剧/有声/二次元音频，非现代中文流行歌曲） | 是（音频内容为广播剧/语音，不是歌曲） | 内容类型不匹配；条款未核实 | 无 | 不接入（不覆盖中文流行歌曲） |
| udio | searchMusic / getMediaSource / getTopLists / getLyric | `www.udio.com` | 需登录/Cookie | 无（AI 生成音乐，非中文现代流行） | 是（AI 生成音频） | 需账号凭据；AI 生成内容版权状态不明确 | 无 | 不接入 |
| yinyuetai（音悦台） | searchMusic / searchArtist / getArtistWorks / getMediaSource | `search-api.yinyuetai.com`、`video-api.yinyuetai.com`、`person-api.yinyuetai.com`、`www.yinyuetai.com` | 无 | 中（MV/现场视频为主，非录音室音频） | 名义可解析视频音频 | 视频平台，MV 音频非完整歌曲录音；条款未核实；站点历史经营异常 | 无 | 不接入（视频音频不作为播放源；可归 D 类发现） |
| youtube | searchMusic / getMediaSource | `www.youtube.com`、`http://127.0.0.1` | 依赖本地 `127.0.0.1` 代理/解析服务 | 中（用户上传，版权状态不明） | 依赖外部本地服务 | 需用户自备本地代理服务；明文 `http://127.0.0.1`；违反「普通用户零配置」与「不新增明文 HTTP」 | FuoEvolve 已有 `provider/ytmusic`（官方只读发现） | 不接入该插件；维持 D 类官方跳转 |
| suno | getLyric / getTopLists | `studio-api.suno.ai` | 需账号 Cookie | 无（AI 音乐榜单/歌词） | **无 `getMediaSource`** | 需账号凭据 | 无 | 不接入 |
| navidrome | searchMusic / searchAlbum / searchArtist / getAlbumInfo / getMediaSource | 无固定主机（用户配置服务器） | 用户自有服务器 URL + 账号 | 取决于用户自有曲库 | 是 | 用户自有服务，C 类 | FuoEvolve 本地音乐/Navidrome 生态外扩，不在默认体验 | 仅作为**可选高级扩展（C 类）**，需用户自行配置，不算零配置来源 |
| webdav | searchMusic / getMediaSource / getTopLists | 无固定主机（用户配置服务器） | 用户自有 WebDAV URL + 账号 | 取决于用户自有曲库 | 是 | 用户自有服务，C 类 | 无 | 同上，仅可选高级扩展 |
| airsonic | searchMusic / searchAlbum / searchArtist / getAlbumInfo / getArtistWorks / getMediaSource / getLyric / getTopLists | 无固定主机（用户配置服务器） | 用户自有服务器 URL + 账号 | 取决于用户自有曲库 | 是 | 用户自有服务，C 类 | 无 | 同上，仅可选高级扩展 |
| geciwang（歌词网） | getLyric | `zh.followlyrics.com` | 无 | 仅歌词 | 无 | 非音源 | 无 | 不接入（非播放来源） |
| geciqianxun（歌词千寻） | getLyric | `so.lrcgc.com` | 无 | 仅歌词 | 无 | 非音源 | 无 | 不接入（非播放来源） |

## 3. 与 FuoEvolve 既有 `provider/musicfree` 的关系

- FuoEvolve 已有 `provider/musicfree` 模块，其中仅接入 Audiomack 作为单一试点（欧美独立音乐，非中文流行）。
- K6.20 审计未发现 MusicFree 生态中存在「不依赖用户自有服务器/账号、能覆盖中文现代流行、且可合法完整播放」的新插件；因此 **K6.20 不新增任何 MusicFree 插件接入**，既有 Audiomack 试点保持原状、不进入中文曲库覆盖统计。
- 仓库明确因收到告知函移除国内音乐厂商源，从侧面说明「通过第三方插件/脚本抓取国内音乐平台」的授权风险；与 K6.20 不绕过会员/付费/试听、不把未授权来源当默认的边界一致。

## 4. 结论

1. MusicFree 插件生态当前 **不能提供** 可默认集成（A 类）的中文现代流行完整播放来源。
2. 可保留的只有：
   - **D 类发现/跳转**：Bilibili / YouTube 官方页面（FuoEvolve 已有官方只读发现与跳转，不提取音频）；
   - **C 类可选高级**：Navidrome / WebDAV / Airsonic 用户自有服务器（需用户自行配置，不计入零配置主方案）。
3. 不接入 kuaishou / maoerfm / udio / yinyuetai / suno / youtube 插件；不复制插件代码或凭据；不将其计入 K6.20 新增可播放中文歌曲。
4. 证据：`docs/evidence/k6-20/musicfree-plugin-inventory.json`（13 个插件的能力、主机、凭据需求、处置）。
