# K6.13 专项 A：官方平台合作推进状态

> 证据目录：`docs/evidence/k6-13/platform-partnership-status.json`、`docs/evidence/k6-13/platform-applications/`
> 依据：K6.12 平台调查（`docs/k6-12-market-platform-access.zh-CN.md`、`docs/evidence/k6-12/`）

## 1. 总结论

- 四个平台均已完成统一项目介绍与平台专属申请材料（底稿）；
- **所有平台状态均为 `APPLICATION_PREPARED`**；
- **未实际提交申请、未联系平台、未取得任何回执、SDK、沙盒、合作或授权**；
- 执行 AI 未签署任何合同、未付款、未承诺商业条款；
- 本阶段不宣称任何平台“已接入”或“已合作”。

## 2. 平台状态表

| 平台 | 官方入口 | 状态 | 是否提交 | 回执 | 材料 |
|---|---|---|---|---|---|
| QQ 音乐（TME） | `https://open.y.qq.com/` | `APPLICATION_PREPARED` | 否 | 无 | `project-intro`、`qqmusic-application` |
| 酷狗音乐 | `https://open.kugou.com/` | `APPLICATION_PREPARED` | 否 | 无 | `project-intro`、`kugou-application` |
| 网易云音乐 | `https://music.163.com/st/developer/` | `APPLICATION_PREPARED` | 否 | 无 | `project-intro`、`netease-application` |
| 咪咕音乐 | `https://open.migu.cn/` | `APPLICATION_PREPARED` | 否 | 无 | `project-intro`、`migu-application` |

状态词表（任务书）：`NOT_CONTACTED`、`APPLICATION_PREPARED`、`APPLICATION_SUBMITTED`、`UNDER_REVIEW`、`SANDBOX_GRANTED`、`CONTRACT_PENDING`、`APPROVED`、`REJECTED`、`NO_RESPONSE`。项目负责人实际提交后应更新状态并保留回执/邮件/工单。

## 3. 各平台已知官方信息与待确认问题

### QQ 音乐

已知（K6.12 公开页面）：`open.y.qq.com` 列出登录授权、OpenAPI、TME Connect；授权后合作产品可获取音乐流并控制，覆盖移动应用、网站/小程序、智能硬件、车载、公播。

待确认：第三方独立音乐 App 申请资格、Android/iOS/Desktop 支持范围、搜索/元数据/播放/缓存/下载权限、账号授权机制、会员权益边界、音质档位、播放地址有效期、商业化要求与收费、授权地域、沙盒/试用。

### 酷狗音乐

已知（K6.12 公开页面）：曲库开放计划提供 Android/iOS SDK 播放组件、按调用次数计费、接入应用需注明酷狗提供；公开页面未见下载或离线缓存授权。

待确认：最新官方 SDK 文档、第三方音乐应用集成资格、搜索/播放能力、曲库规模与版权覆盖、按量计费与免费额度、商业使用限制、缓存/下载限制、会员权益处理、后台播放、音质选择、测试 SDK/试用。

### 网易云音乐

已知（K6.12 公开页面）：开放平台列出移动应用、IOT、云音认证、游戏联运、网页应用、活动接入，强调内容/营销/推荐接口；首页未明确给出第三方 App 完整曲目播放地址 API。

待确认：是否提供完整歌曲播放能力、第三方 App SDK、跨平台集成、普通用户使用、登录/会员要求、商业授权费用、测试沙盒。

### 咪咕音乐

已知（K6.12 公开页面）：开放合作平台给出注册、审核、开发、测试、签约上线流程；业务合作含智能硬件、车载、可穿戴、儿童设备、数字音乐推广、直播互动、智能语音、试听下载。首页“试听下载”位于 IVR/语音内容语境，不能推定为音乐文件下载许可。

待确认：完整歌曲播放能力、第三方 App SDK、跨平台集成、普通用户/登录/会员、商业授权费用、测试沙盒、手机 App 合作范围。

## 4. 交付材料

- 统一项目介绍：`docs/evidence/k6-13/platform-applications/project-intro.zh-CN.md`（含待填写字段，未虚构用户规模、商业化计划、联系方式）；
- QQ 音乐申请底稿：`qqmusic-application.zh-CN.md`；
- 酷狗调查与申请底稿：`kugou-application.zh-CN.md`；
- 网易云申请底稿：`netease-application.zh-CN.md`；
- 咪咕申请底稿：`migu-application.zh-CN.md`。

## 5. 边界

- 不因为官方网页提到某能力就推断 FuoEvolve 已获授权；
- 不把“准备好申请材料”写成“已提交”或“已获合作”；
- 不把“试听下载”（IVR 语境）当作音乐文件下载许可；
- 未取得官方 SDK/沙盒前，不建立假官方 Provider，不伪造接入成功。
