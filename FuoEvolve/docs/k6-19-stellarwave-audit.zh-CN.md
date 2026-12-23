# K6.19 任务 B：星澜 StellarWave 专项审计与接入

## B1 固定上游版本与许可证

| 项 | 值 |
| --- | --- |
| 上游 A（有效脚本） | `https://github.com/pdone/lx-music-source`，分支 `main`，HEAD `6e1489f1657299c2276da6304f10a9a09370c84d`（2026-12-21T20:45:53+08:00），仓库无 license 字段（GitHub API `license=null`） |
| 脚本路径 | `xinglan/latest.js`（== `xinglan/4.0.2.js`，blob sha `f12581f4…`） |
| 文件指纹 | 74,386 字节（raw 下载）/ 76,028 字节（含 BOM 差异），SHA-256 `d186346cec8f813dc447bebcc4d5a29a5ad41f62c90102edb196d67cc870eaf2` |
| 头部声明 | `@version v4.0.2`、`@license MIT`、`@update 2026-11-06`、1642 行 |
| 获取方式 | 代理 `git clone --depth 1` 后 `git cat-file blob HEAD:xinglan/latest.js`，未执行脚本；`raw.githubusercontent.com` 直连受 schannel 握手限制，未作为版本依据 |
| 上游 B（参考仓库） | `https://github.com/lick563/Xinglan-aggregate-sound-sources`，默认分支 `main`，HEAD `c858e902…`，pushed_at 2026-11-05；**仓库根只有 `.gitignore`、`LICENSE`（35,149 字节）、`README.md`（15,848 字节），没有任何脚本文件**；README 自称 MIT 徽章/许可证，但 GitHub API 识别为 GPL-3.0，README 引用不存在的 `stellarwave.js` 与 `your-repo` 占位 Releases 链接 |
| 许可证结论 | 上游 A 头部 MIT 声明与仓库无 license 字段并存；上游 B 许可证标识矛盾且无脚本。**不把两者之争当作可自由复制的依据**：本专项只按公开接口行为重新实现合规部分，不复制脚本代码、不移植混淆运行时、不复用任何内嵌凭据 |
| 获取时间 | 2026-12-22（本机时间，GMT+8） |

原始脚本与依赖文件仅保存在仓库外临时审计目录 `$TEMP/k6-19-upstream/`，未进入 FuoEvolve 仓库。

## B2 逐后端台账（静态审计 + 真实接口探测）

台账完整代码见 `provider/stellarwave/src/commonMain/kotlin/org/feeluown/mobile/provider/stellarwave/StellarWaveBackends.kt` 的 `AUDITED_BACKENDS`。下表为报告视图；**"名称"不等于独立服务**，下划线标注底层同源去重。

| 后端 ID | 平台 | API 域名/主机 | 运营方 | 接口 | 凭据要求 | 许可/条款 | 真实探测结果 | 最终状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `gdstudio-wy` | wy | `music-api.gdstudio.xyz` | 第三方公开接口 | GET `/api.php?types=url&source=netease&id=&br=` | 无 | 条款未核实 | 320k mp3：200/0.99s、`br=320`、`size=12087507`；740/999：200、返回 `.flac`、`br=883`、`size=33379113`。两种均解码通过 | **可接入**（限流+缓存） |
| `vkeys-v3-tx` | tx | `api.vkeys.cn` | 落月 API | GET `/music/tencent/song/link?mid=&quality=8` | 无 | 条款未核实 | 200/0.27s、`code=0`、`kbps=319kbps`；URL 301s/320k mp3，解码通过；高音质档位曾触发 `110001 账号被风控` | **可接入**（仅 quality=8，失败冷却） |
| `hyw-music` | tx/wy/kw/kg/mg | `103.79.184.97` | HYWmusic | 公益 API | 内嵌 `HELLO_WORLD_SECRET_KEY` + 卡密（值已脱敏 `6C1F-****`），未复制进 App | 未知 | 未调用（禁止复制凭据） | **拒绝**（内嵌凭据） |
| `baiji-kg` | kg | `103.79.184.97` | 白姬 | GET `/api/music/url` | 内嵌 key | 未知 | 未调用 | **拒绝**（内嵌凭据） |
| `baimusic-qq` | tx | `106.55.0.102`（明文 IP） | baimusic | AES/HMAC 魔数协议 | 内嵌 `_REQ_KEY/_IV/_RESP_KEY/_HMAC_KEY` | 未知 | 未调用 | **拒绝**（明文+混淆凭据） |
| `317ak` | tx | `api.317ak.cn` | 317ak | GET `/api/yinyue/qqyinyue` | URL 内嵌 `ckey`（值已脱敏 `ZK76****`） | 未知 | 连接失败（curl 000） | **拒绝**（内嵌凭据+不可达） |
| `canxiang-wy` | wy | `api.canxiang.cn` | 残像 | GET `/api/wyymusic` | 内嵌 `token`（值已脱敏 `canxiang_****`） | 未知 | 8s 超时 | **拒绝**（内嵌凭据） |
| `yunmge-kw` | kw | `api.yunmge.com` | 云萌阁 | GET `/kuwo` | 内嵌 `key=yunmge_key&token=yunmge_token` | 未知 | 200 但返回 HTML | **拒绝**（内嵌凭据+非 JSON） |
| `fishapi-signed` | tx/wy/kw/kg/mg | `music.gdstudio.xyz` | 与 `gdstudio-wy` 同源 | POST `/api.php` + 动态 md5 签名 | 依赖 Google translate 编码的 secret | 未核实 | 与无签名 gdstudio 同底层 | **去重拒绝**（同源，只保留无签名合规部分） |
| `kuwo-stream` | kw | `175.27.166.236:8928`（明文 IP） | 酷我流媒体 | GET `/kwstream?id=&level=` | 无 | 未核实 | 200 返回 `fLaC` 字节（10s 未读完） | **拒绝**（明文 HTTP + 裸 IP，不放宽策略） |
| `nianxin-wy-http` | wy | `music.nxinxz.com`（明文） | 念心 | GET `/wy.php` | 无 | 未核实 | 404 | **拒绝**（明文 HTTP） |
| `haitang-resolve` | tx/kw/kg/mg | `musicserver.haitangw.cc`、`qt.haitangw.net` | 云记/海堂 | POST `/v1/music/resolve-url` | 需客户端签名 | 未核实 | 200 但 `APP_UPGRADE_REQUIRED` / `AUTH_CREDENTIALS_REJECTED`（sign:missing） | **拒绝**（需客户端授权） |
| `wwwweb-kw` | kw | `c.wwwweb.top` | HelloWorld 备用 | POST `/music/url` | 空 `X-Api-Key` | 未核实 | 403 Forbidden | **拒绝**（不可达） |
| `xinghai-main` | tx/wy/kw/kg/mg | `yy.zddyr.top` | 星海主 | GET `/lx/api/` | 无 | 未核实 | curl 000（不可达） | **拒绝**（不可达） |
| `xinghai-aggregate` | kw/kg/mg | `api.xinghai.com` | 星海聚合 | GET `/lx/api/` | 无 | 未核实 | 8s 超时 | **拒绝**（不可达） |
| `ygking-qq` | tx | `api.ygking.cn` | ygking | GET `/api/song/url` | 无 | 未核实 | curl 000 | **拒绝**（不可达） |
| `ffapi` | 全平台 | `ffapi.cn` | FFAPI | GET `/int/v2/songurl?url=` | 无 | 未核实 | curl 000 | **拒绝**（不可达） |
| `cenguigui-wy` | wy | `api.cenguigui.cn` | 笒鬼鬼 | GET `/api/netease/music_v1.php` | 无 | 未核实 | 404 | **拒绝**（接口失效） |
| `a-aa-cab` | tx | `a.aa.cab` | HelloWorld QQ | GET `/qq.music` | 无 | 未核实 | 200 返回「已不对外开放」HTML | **拒绝**（已关闭） |
| `nianxin-vip` | tx/wy/kw/kg/mg | `music.nxinxz.com`、`mcp.nianxinxz.com` | 念心 | GET `/kgqq/*.php` | 无 | 涉 SVIP 路径 | 全部 404 | **拒绝**（不可达+SVIP） |
| `oiapi-preview` | wy | `oiapi.net` | 溯音 | GET `/api/Music_163` | 无 | 未核实 | 200/0.10s，但 30.000s/128kbps/481,115 字节 | **拒绝**（试听片段，禁止当完整曲目） |
| `vkeys-v2-trial` | tx | `api.vkeys.cn` | 落月 API | GET `/v2/music/tencent/geturl` | 无 | 未核实 | 200 但 `quality=音乐试听`、`25kbps`、`0.92MB`，URL 404 | **拒绝**（试听片段） |
| `official-duplicate` | 全平台 | `y.qq.com`、`music.163.com`、`mobi.kuwo.cn`、`wwwapi.kugou.com`、`music.migu.cn` | 各平台官方 | 官方 vkey/eapi 等 | 可选 Cookie | 平台条款 | 与 FuoEvolve 既有原生 Provider 重复 | **去重拒绝**（不重复接入） |

### 底层 API/域名去重结论

- `gdstudio-wy` 与全豆要 `qdy-gdstudio-wy` 同为 `music-api.gdstudio.xyz/api.php` → **同一底层服务**，E3 有效独立来源数只计 1。
- `vkeys-v3-tx` 与星澜 `vkeys` 后端同为 `api.vkeys.cn` → 内部去重，只保留实测可用 v3 路径。
- `xinghai-main`（yy.zddyr.top）与 `xinghai-aggregate`（api.xinghai.com）是**不同服务**，但均不可达，均隔离。
- 星念心/全豆要念心系列（music.nxinxz.com）同源；长青海棠/云记海堂（175.27.166.236 / haitangw.*）同源；两者均隔离。

## B3 调度机制核实（不复制脚本运行时，按 FuoEvolve 架构独立实现）

| 机制 | 星澜脚本实际做法 | 核实结论 | FuoEvolve 实现 |
| --- | --- | --- | --- |
| 多后端选择/排序 | `BACKEND_POOLS`（tx/wy/kw/kg/mg/qs），`pickBackends` 按平台与音质过滤；kw 高音质排除"酷我流媒体" | 后端池按平台隔离，但**部分后端共享底层域名** | `AggregateBackendSpec.platform` 过滤 + `priority`，`upstreamKey` 去重标注 |
| 并发数量 | `resolveFromBackends`：head 3 个 `Promise.any` 并发，tail 顺序 | 有界并发，但未取消落败请求 | `AggregateBackendScheduler(maxConcurrent=3)` 并发竞速并取消落败请求 |
| 单后端超时 | 各 fetch 8–15s 不等，无全局单后端熔断；`Promise.any` 在全部失败时才 reject | 慢后端可能拖累首包 | `withTimeout(spec.timeout)`，超时分类 `Timeout`，进入冷却 |
| 失败回退 | `Promise.any` 失败后顺序尝试 tail；记录 errors | 回退真实存在，但错误原因被字符串拼接 | 成功/失败轨迹逐后端记录到 `AggregateBackendAttempt`，含 `failureKind` 与脱敏 reason |
| 请求合并 | `INFLIGHT` Map + `withUrlCache`，key=`source-songId-targetQuality` | 有 in-flight 合并，防重复请求 | `AggregateScheduler` 以 source/backend/platform/songId/quality 为 key 合并，follower 标记 `coalesced` |
| 缓存 | `CACHE_TTL=1200000`（20min）、`CACHE_MAX_ENTRIES=500` | 仅 URL 缓存，无持久化 | 复用 `ProviderHttpClient` 的 SafeRead 缓存/持久缓存能力；聚合层不做第二份无界缓存 |
| 限流 | `acquireRateSlot` 3 次/秒，最大等待 1500ms | 有本地速率控制，但 gdstudio 实测仍触发 Cloudflare 1015 | 调度器冷却 + 应用层限流/退避；429 分类 `RateLimited` |
| 平台歌曲 ID 映射 | TX 用 `songmid/strMediaMid`，WY 用数字 id，KW 用 rid，KG 用 hash，MG 用 copyrightId | ID 不能混用，否则解析错歌 | 搜索命中统一编码 `platform:songId`，解析时按平台分派，不跨平台上送 |
| 音质映射 | `MUSIC_QUALITY` 中 wy 无 `@wy_cookie` 时仅 `128k/320k/flac`；不支持的档位回退到列表**最后一项（最低档）** | 与 README「全平台高音质」宣称不一致；回退方向错误 | 显式 `selectQuality` 就近降级并标注 `degradedFromRequest`，不伪造高音质 |
| 后端失效隔离 | 脚本后端池内失败只抛错，无健康状态持久化 | 失败原因不可观测 | `AggregateBackendHealth`（Healthy/Degraded/CoolingDown/Unavailable/Unknown + 连续失败 + 最后成功/失败时间） |

## B4 FuoEvolve 星澜适配器接入说明

- 模块：`provider/stellarwave`；Provider ID：`stellarwave-aggregate`；Factory：`StellarWaveProviderFactory`。
- 合规后端：`gdstudio-wy`（wy 320k mp3 / 740→FLAC）与 `vkeys-v3-tx`（tx 320k mp3）。其余后端全部保留在审计台账但不进入调度候选。
- 搜索：`AggregatePlatformSearch` 对 wy/tx/kw/kg 公开搜索；咪咕公开搜索返回 HTML，明确不作为搜索来源。
- 解析：`resolveDetailed()` 返回完整后端轨迹与质量声明；`resolve()` 返回 `PlaybackPayload`，质量证据一律 `ProviderDeclared`，`isLossless=false`。
- 安全：HTTPS-only、host 白名单、IP 字面量/私网拒绝、明文音频 URL 仅审核 CDN 升级、URL 脱敏、有界读取与 JSON 深度上限。
- 测试：`provider/stellarwave/src/commonTest`（MockEngine：注册/台账/搜索/解析/隔离/白名单）；`src/desktopTest` 真实网络 opt-in（见任务 E 报告）。
