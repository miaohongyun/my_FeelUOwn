# K6.11-A 任务 B：B 站官方开放接口与授权边界调查报告

## 1. 结论

公开资料中，**没有发现 B 站官方开放平台提供面向第三方音乐 App 的视频播放地址、独立音频流、下载或缓存接口**。

官方可见能力集中在账号授权、用户公开信息、视频稿件管理、数据开放、专栏、直播、SDK 与 Webhooks。官方外链播放器允许在站外嵌入 B 站播放器，但播放仍由 B 站播放器完成，并不授予第三方 App 提取音源、缓存或下载的权利。

音乐开放平台“聚光”面向歌手、演奏者、作词人、作曲人、制作人，提供作品管理、词曲/音画版权服务、宣推和商业化服务；公开页面未给出第三方 App 音频流/CDN 分发说明。

因此：

- 可以把 B 站作为**发现入口 + 官方播放器跳转/嵌入**候选。
- 不能把 B 站视频当作可下载音乐库。
- 不能把社区维护的 `playurl`/`search` 接口当作官方稳定 API。
- 不能把匿名可访问当作商用授权。
- 不能复制 Cookie、Token、会员凭据或借用第三方账号。

## 2. 接口分类

| 类别 | 具体入口 | 本次观察结论 | 生产可用性 |
|---|---|---|---|
| 官方公开文档 | `https://open.bilibili.com/doc` | 开放能力见下节；无播放地址/音频流/下载/缓存 | 仅可评估账号授权与稿件管理等能力 |
| 官方授权 API | OAuth2 文档与 `api.bilibili.com/x/account-oauth2/v1/token` | 需入驻、应用申请、`client_id`/`secret`、用户授权；示例 scope 为 `USER_INFO`/`ATC_DATA`/`ATC_BASE` | 不能直接用于音乐音源 |
| 官方外链播放器 | `https://player.bilibili.com/player.html?bvid=...` | 支持 `aid`/`bvid`/`cid`/`seasonId`/`episodeId` 等参数 | 可作为跳转/嵌入播放方案，不等于音源授权 |
| 官方音乐开放平台 | `https://music.bilibili.com/` | 作品管理、词曲/音画版权服务、创作活动、宣推、商业化 | 需洽谈合作；公开页面未给出第三方 App 播放接口 |
| 社区维护非官方接口 | `/x/player/playurl`、`/x/web-interface/search/type` | 本次仅用于取证与发现能力测试 | 不作为生产 Provider 依赖 |
| 需登录接口 | 多数用户态能力 | 本次未登录、未取 Cookie | 不尝试 |
| 需会员接口 | 杜比/FLAC/高码率等可能涉及会员 | 本次未绕过、未验证会员态 | 不尝试 |

## 3. 官方开放平台可见能力

证据：`docs/evidence/k6-11a/official-open-platform-doc.html`、`.headers`（HTTP 200）。

页面明确列出：

- 账号授权：B 站账号授权、账号绑定。
- 用户管理：获取用户公开信息。
- 视频管理：视频稿件的发布、删除、查询。
- 数据开放：用户授权后的用户数据、稿件数据等。
- 专栏管理：专栏稿件的发布、删除、查询。
- 直播能力：开播和直播间消息长连。
- 客户端/服务端 SDK。
- 运营规范、处罚规则、状态码、沙盒环境、Webhooks、常见问题。

**未见**：

- 视频播放地址获取。
- DASH/FLAC 音频流获取。
- 下载或缓存授权。
- 第三方音乐 App 播放接口。

## 4. 官方 OAuth2

证据：`docs/evidence/k6-11a/official-oauth2-doc.html`、`.headers`（HTTP 200）。

文档明确：

- 使用前需完成开放平台入驻和应用申请，获得 `client_id` 和 `secret`。
- 用户同意授权后返回 `code`。
- 第三方用 `code`、`app_id`、`app_secret` 换取 `access_token`。
- 新增接口权限（scope）需要用户重新授权并勾选。
- `access_token` 用于访问用户基本信息或其他已授权资源接口。

示例响应中的 scopes 为 `USER_INFO`、`ATC_DATA`、`ATC_BASE`。文档未出现视频播放、音频流、下载或缓存 scope。

## 5. 官方外链播放器

证据：`docs/evidence/k6-11a/external-player-doc.html`、`.headers`（HTTP 200）、`embed-player.html`、`.headers`（HTTP 200）。

官方页面明确：

- 引用地址：`https://player.bilibili.com/player.html`
- 示例：`<iframe src="//player.bilibili.com/player.html?bvid=BV1B7411m7LV" ...>`
- 参数：`aid`、`bvid`、`cid`、`seasonId`、`episodeId`、`poster`、`autoplay`、`muted`、`t`、`danmaku`、`kind`、`refer`、`p`。

该能力说明 B 站提供站外播放入口，但没有授予第三方 App 获取独立音频流、缓存或下载的权利。它只适合“发现 + 跳转/嵌入”。

## 6. 音乐开放平台“聚光”

证据：`docs/evidence/k6-11a/music-bilibili.html`、`.headers`（HTTP 200）。

页面明确：

- 作品管理：多元化介质管理，词曲、音画版权服务。
- 创作活动。
- 作品宣推。
- 作品商业化：推广作品到站内站外。
- 面向歌手/演奏者、作词人/作曲人、制作人。

**未见**：

- 第三方 App 音频流 API。
- 原始音频 CDN 地址分发。
- 下载/缓存授权条款。
- 可自助申请的第三方音乐播放接口。

这更像版权/发行/宣推合作入口，而非可直接集成的音源 API。

## 7. 用户协议边界

证据：`docs/evidence/k6-11a/bilibili-license.html`、`.headers`（HTTP 200）。

关键条款：

- **1.2**：服务限于 B 站平台内；未经书面同意不得商业性使用。
- **1.3**：官方公布的方式是注册、登录、下载客户端、使用服务的唯一合法方式。
- **4.3**：上传者同意 B 站展示、推广内容，并允许 B 站自行或委托第三方进行必要处理；这不等于授权任意第三方 App 获取音源。
- **5.6(3)**：未经事先明确书面许可，禁止以机器人、蜘蛛、爬虫等自动程序或脚本获取平台服务、内容、数据。
- **8.5**：B 站自制或经授权取得的独占内容，未经许可不得私自转载、传播和提供观看服务。

这些条款直接排除了把网页端接口批量抓取当作生产音源的路径。

## 8. 社区非官方接口风险

本次为取证使用了 `view`、`playurl`、`search/type` 等网页端接口，均未携带 Cookie/凭据。首次匿名搜索曾返回 `412 Precondition Failed`，证据：`search-api.headers`；加入普通浏览器 UA 与 `Referer` 后部分请求返回 200，证据：`search-api-retry.headers` 与 `Q*.json`。

必须明确：

- 这些接口不属于 `open.bilibili.com` 官方开放平台。
- 它们可能随时风控、变更或停止。
- 它们不能作为生产 Provider 的稳定依据。
- 社区整理仓库 `SocialSisterYi/bilibili-API-collect` 页面已声明停止维护并永久关停，且声明收到 B 站委托律师函警告；证据：`community-api-repo-deprecated.html`。
- 本次未复制、保存或使用任何 Cookie、Token、会员凭据。

## 9. 判定

**官方播放接口：未发现。**

可行方向只有：

1. 方案 A：官方外链播放器/分享入口，用于发现与跳转。
2. 方案 B：绕过平台接口，直接联系原创作者取得原始音频和书面授权。
3. 方案 C：未来若官方开放平台新增音乐播放合作接口，再重新评估。

当前不具备生产接入 B 站音源的接口与授权基础。
