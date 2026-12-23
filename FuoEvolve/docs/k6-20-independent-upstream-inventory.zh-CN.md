# K6.20-C 独立上游清单与来源分层

- 日期：2026-12-23
- 目的：建立真实独立上游身份体系（C1），判断能否达到「至少 3 个真正独立、符合使用条件、可实际获取完整音频的上游」（C2），并按 A–E 分层（C3）。
- 依据：`k6-20-existing-upstream-stability.zh-CN.md`、`k6-20-lx-source-audit.zh-CN.md`、`k6-20-musicfree-plugin-audit.zh-CN.md`、`k6-20-public-catalog-audit.zh-CN.md` 与证据目录中的探测记录。

## 1. 上游身份表（C1）

判定规则：**多脚本同一 API 不算多来源；同运营方多域名不自动算多上游；同一底层接口被不同适配器/聚合二次代理只计 1 个上游。**

| upstreamKey | API 主机 | 运营方 | 实际服务集群/转发层 | 最终音频主机 | 是否与既有来源共享底层 | 是否被其他聚合二次代理 | 处置 | 分层 |
|---|---|---|---|---|---|---|---|---|
| `gdstudio-api-php` | `music-api.gdstudio.xyz` | music.gdstudio.xyz（第三方公开接口，条款未核实） | Cloudflare 前置（`server: cloudflare`、`cf-cache-status: DYNAMIC`） | `m701/m801.music.126.net`（网易云 CDN） | 星澜 `gdstudio-wy` 与全豆要 `qdy-gdstudio-wy` 共享，已去重 | 星澜/全豆要/星海脚本均引用它；以本项为唯一上游 | 仅限低频（批量场景熔断） | **B 类** |
| `vkeys-api` | `api.vkeys.cn` | 落月 API（第三方公开接口，条款未核实） | 自建服务 + 业务层账号风控（`code 110001`） | `ws.stream.qqmusic.qq.com`（QQ 音乐 CDN） | 否 | 星澜 `vkeys-v3-tx` 直接调用 | 仅限低频 | **B 类** |
| `xunhuisi-store` | `api.xunhuisi.store` | 巡回寺 API（第三方公开接口，条款未核实） | 独立 API（nginx；响应 `api: 巡回寺API`、`ck_info: 车机版HD通道`） | `isure6.stream.qqmusic.qq.com`（QQ 音乐 CDN） | 否（与 vkeys 不同 API 运营方，虽最终同为 QQ CDN） | 未发现被其他脚本二次代理 | 注册不默认启用 | **B 类** |
| `bileizhen-top` | `api.bileizhen.top` | 北雷镇 API（第三方公开接口，条款未核实） | 独立 API（Express/Edge，`X-Powered-By: Express`） | 302 → `m701/m801.music.126.net`（网易云 CDN，已升级 HTTPS） | 否（与 gdstudio 不同 API 运营方，虽最终同为网易云 CDN） | 未发现被其他脚本二次代理 | 注册不默认启用 | **B 类** |
| `xinghai-kxwa` | `yy.kxwa.top` | 星海音乐源（第三方统一接口，条款未核实） | `service=unified` 统一聚合实现，具体上游构成未公开；notice 声明第三方调用受总体 QPS 限制 | `m701/m801.music.126.net`（网易云）、`fsandroid.tx.kugou.com`（酷狗） | 脚本同时引用 gdstudio/chksz，但 `yy.kxwa.top` 自身为独立 API 域名；**是否二次代理未公开 → 保守降权** | 存在聚合二次代理可能，独立性证据不足 | 注册不默认启用 | **B 类（独立性存疑）** |
| `chksz` | `api.chksz.com` / `api.chksz.top` | 茶课山庄 | 旧域名全 404；新域名 401 需 apikey | 未获取 | 否 | 被非常刀/杰翔/星海脚本引用 | 隔离 | **C 类（需用户自有凭据）** |
| `lzmhhh` | `music.lzmhhh.com` | 林志明 API | 401 NEED_PASS | 未获取 | 否 | 被轻量音源/杰翔引用 | 隔离 | **C 类** |
| `yaohud` | `api.yaohud.cn` | 妖狐 API | 400 需 key | 未获取 | 否 | 被杰翔引用 | 隔离 | **C 类** |
| `ikunshare` | `api.ikunshare.com` | ikunshare | 需 X-Request-Key 卡密 | 未获取 | 否 | 被豆包/星澜引用 | 隔离 | **C 类** |
| `yuafeng` | `api-v2.yuafeng.cn` | yuafeng | 脚本内嵌 apikey | 未获取 | 否 | 被杰翔引用 | 隔离 | **E 类（内嵌秘密）** |
| `huibq` | `lxmusicapi.onrender.com` | huibq | 硬编码 API_KEY；onrender 休眠超时 | 未获取 | 否 | 被豆包/全豆要引用 | 隔离 | **E 类（内嵌秘密 + 不可达）** |
| `lerd` | `api.music.lerd.dpdns.org` | lerd | `/init.conf` 正常，但 POST 契约不匹配（400 source not match / 500） | 未获取 | 否 | 被聚合API接口脚本使用 | 隔离 | **E 类（暂不可用）** |
| `qjqq` | `metings.qjqq.cn` | qjqq | `success=true` 但 `data.url` 恒空 | 无 | 否 | 被轻量音源引用 | 隔离 | **E 类（不返回可用地址）** |
| `bugpk` | `api.bugpk.com` | bugpk | 返回网易外链跳转页 HTML（107KB `text/html`） | 无（非音频） | 否 | 被杰翔引用 | 隔离 | **E 类（HTML 非音频）** |
| `yutang` | `api.yutangxiaowu.cn` | 雨棠小屋 | HTTP 500 | 未获取 | 否 | 被轻量音源引用 | 隔离 | **E 类（不可达）** |
| `kangqiovo` | `ncm.kangqiovo.com` | 康桥 | 超时 | 未获取 | 否 | 被轻量音源引用 | 隔离 | **E 类（不可达）** |
| `xinghai-tx/kw/mg` | `yy.kxwa.top` | 星海音乐源 | tx 403 仅认证用户；kw 返回 `.php` 中转；mg 502 | 未验证 | 同 `xinghai-kxwa` | — | 隔离 | **C/E 类** |
| 豆包/非常刀/杰翔聚合 | 多域名 | 多运营方 | 逐后端均为已审重复/需凭据/不可用 | — | 大量重复 | — | 隔离 | **E 类（重复聚合）** |
| Audius | `api.audius.co` | Audius | 用户上传 | 自有 CDN | **已存在 `changqing-independent`** | 否 | 不新增 | **E 类（授权不明 + 重复）** |
| Jamendo | `api.jamendo.com` | Jamendo | 需 client_id | 自有 CDN | **已存在 `provider/jamendo`** | 否 | 不新增 | **C 类（需凭据）** |
| Internet Archive | `archive.org` | IA | 馆藏 | archive.org | **已存在多个 IA Provider** | 否 | 不新增 | 重复 |
| Wikimedia Commons | `commons.wikimedia.org` | Wikimedia | 馆藏 | upload.wikimedia.org | **已存在 `tongyi-wikimedia`** | 否 | 不新增 | 重复 |
| Bilibili | `api.bilibili.com` | 哔哩哔哩 | 视频平台 | 不提取 | **已存在 `provider/bilibili`** | 否 | 仅官方跳转 | **D 类** |
| Navidrome/WebDAV/Subsonic | 用户自填 | 用户自有 | 用户自有 | 用户自有 | 否 | 否 | 可选高级 | **C 类** |

## 2. 独立上游数量与口径

### 2.1 可实际获取完整音频的独立上游

| 口径 | 数量 | 明细 |
|---|---|---|
| K6.19 基线（真实 Range 校验成功） | 2 | `gdstudio-api-php`、`vkeys-api` |
| K6.20 新增（真实 Range 校验成功，独立 API 运营方） | 3 | `xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`（独立性存疑，保守降权） |
| K6.20 合计（最宽口径） | 5 | 上述 5 个 |
| 其中「公开使用条件明确」的 A 类 | **0** | 5 个均为第三方公开接口且无公开条款 → 全部 B 类 |
| 其中默认启用 | **0** | 新增 3 个仅注册不默认启用；既有 2 个仍不默认启用 |

### 2.2 对 C2「至少 3 个真正独立、符合使用条件」的判定

- **技术上可实际获取完整音频的独立 API 运营方已达到 3 个新增（合计 5 个）**：`xunhuisi-store`（QQ）、`bileizhen-top`（网易云）、`xinghai-kxwa`（网易云+酷狗，独立性存疑）。
- **但「符合使用条件」不满足**：5 个上游均未提供公开、明确的服务条款或授权声明（`ThirdPartyPublicUnverified`），按 B5「无法确认授权/使用条件的来源不能进入生产启用名单」，**不能进入默认启用**。
- 因此如实结论：**K6.20 未达成「3 个 A 类合规独立上游」的目标（A 类 = 0）；只达成「3 个新增 B 类可实际取流独立上游」。** 不为了凑数字把 B 类写成 A 类，也不引入需卡密/内嵌凭据/中转页/HTML 的风险服务。

## 3. 来源分层（C3）

| 分层 | 定义 | 来源 |
|---|---|---|
| **A 类**（公开条件明确、稳定可用、可实际播放） | 默认集成唯一考虑对象 | **无**（0 个） |
| **B 类**（可用但有频率/平台/质量限制） | 谨慎启用（需用户显式开启，不默认启用） | `xunhuisi-store`、`bileizhen-top`、`xinghai-kxwa`、`gdstudio-api-php`、`vkeys-api` |
| **C 类**（需用户合法凭据或独立服务配置） | 可选高级 | `chksz`、`lzmhhh`、`yaohud`、`ikunshare`、`xinghai-tx`、`Jamendo`（client_id）、Navidrome/WebDAV/Subsonic |
| **D 类**（仅搜索或跳转官方） | 仅发现/官方跳转 | Bilibili、YouTube Music、Apple Music、Spotify、网易云/QQ/酷我/酷狗/咪咕官方搜索页与公开分享页 |
| **E 类**（失效、来源不明或不满足安全要求） | 不得启用 | `bugpk`、`qjqq`、`lerd`、`yutang`、`kangqiovo`、`huibq`、`yuafeng`、星海酷我/咪咕、fish/flower/grass/yuningxi、豆包/非常刀/杰翔聚合、Audius 用户上传、Openverse（未验收）等 |

## 4. 结论

1. 上游去重按 `upstreamKey` 执行：星澜 `gdstudio-wy` 与全豆要 `qdy-gdstudio-wy` 共享 `gdstudio-api-php`；星海 `xinghai-wy` 与 `xinghai-kg` 共享 `xinghai-kxwa`；调度器一次解析中同一 `upstreamKey` 只尝试一次（已实现并有测试）。
2. 新增适配器 `provider/publicweb` 的 4 个启用后端覆盖 3 个新 `upstreamKey`，与 K6.19 的 2 个 `upstreamKey` 互不重复。
3. A 类来源仍为 0；普通用户无配置体验（默认启用集合）在 K6.20 不因新增来源而改变——这一点在最终验收中必须如实反映为整体产品 NO-GO 的关键原因之一。
