# K6.21 安全与合规审查报告（K6.21-G）

- 日期：2026-12-23
- 基线：`05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）
- 证据：`docs/evidence/k6-21/security-audit-baseline.json`、`tv-lyrics-prototype-tests.json`、`copyright-admission-ledger.json`。
- 总结论：**PASS**（工程安全边界未放宽；新增电视歌词原型满足安全要求；无真实凭据/敏感播放 URL 泄漏）。

## 1. 网络安全基线（相对 K6.20 无放宽）

| 检查项 | 结果 | 依据 |
|---|---|---|
| 不关闭 TLS / 不信任用户 CA | PASS | `network_security_config.xml`、`AndroidManifest.xml` 未改；commonMain 无 TrustAll/ALLOW_ALL 实现 |
| 不放宽 SSRF | PASS | `AggregateUrlPolicy.validateOrUpgradeAudioUrl` 与 `LxNetworkPolicy` 未改；拒绝私网/回环/非标准 IPv4 |
| 不任意扩大明文 HTTP | PASS | `base-config cleartextTrafficPermitted=true` 为 K6.18 起已知问题（局域网自建曲库/Navidrome/Alist/WebDAV 保留），K6.21 未扩大、未新增明文域名 |
| 不泄漏 Cookie/Token/真实播放地址 | PASS | `SensitiveUrlLog` 8 处脱敏、`AggregateUrlPolicy.redact` 保留；新增/修改源码无 `println`/`Log.`/`printStackTrace` |
| 不绕过会员/DRM/付费/卡密 | PASS | K6.21 按 B 阶段版权准入纪律，未引入任何绕过实现；下载许可 fail-closed 逐曲门控保持 |
| 不开放不必要局域网服务 | PASS | 电视歌词原型仅定义会话/快照状态机，**不启动任何网络监听**（HTTP 层由宿主按需绑定） |

## 2. 电视歌词临时会话原型安全边界（任务 E3）

新增 `feature/cast` 内 `TvLyricsSession.kt`、`TvLyricsSnapshot.kt`（零新依赖、未新建模块、未改现有 `CastController`）：

1. **临时会话授权与过期**：单活跃会话绑定、TTL=10 分钟、一次性授权 token 消费后拒绝重放、跨会话 token 识别与拒绝、过期会话清理释放活跃绑定；停止投屏可主动失效。
2. **不暴露音源地址与凭据**：`TvLyricsTrackIdentity` 与 `TvLyricsSnapshot` 仅含展示字段（歌曲 ID/标题/歌手/专辑/歌词/时间），不含音源 URL、鉴权头、Cookie、签名或用户凭据。
3. **不将歌词服务变成通用局域网代理**：路径白名单仅 `/lyrics/{sessionId}`（页面）、`snapshot`、`app.js`、`style.css`；`looksLikeProxyAttempt` 拒绝 `://`、`..`、`%2e`、`%2f`、`/proxy`、`/fetch`、`/stream`、`url=`、`uri=`、`target=` 等；`looksLikeSensitivePayload` 拒绝任何查询参数及 `cookie/authorization/vkey/secret/password/credential/headers` 等关键字。
4. **不伪造逐字歌词**：`hasWordTiming` 仅在存在真实逐字时间片时为 true，缺省输出空数组，电视端回退整句高亮。
5. **测试守护**：`TvLyricsSessionTest` 13 项 + `TvLyricsSnapshotTest` 4 项实际执行通过（含路径穿越/代理尝试/敏感载荷/过期/跨会话/重放拒绝）。注意：`TvLyricsSessionManager` 默认 `random = Random.Default`，KDoc 已明确生产环境须注入平台安全随机源（如 SecureRandom），当前仅为安全架构原型、未接入真实 HTTP 监听。

## 3. 版权与凭据合规（任务 B）

- 35 个候选逐项版权准入审计（`copyright-admission-ledger.json`），A 类 0，未将任何 B/C/D/E 类来源升级为 A 类凑数；未引入需账号 Cookie、卡密或脚本内嵌凭据的后端。
- 五大商业平台官方合作调查（`official-platform-survey.json`）明确区分「官方搜索链接」与「第三方完整播放权限」，未把官方跳转冒充 App 内播放。
- K6.20 既有 `publicweb-aggregate` 三个 B 类上游仍仅注册、默认不启用，K6.21 未改动其默认状态。

## 4. 最终脱敏扫描

对全部 `docs/k6-21-*.zh-CN.md`、`docs/evidence/k6-21/` 及 `feature/cast` 新增源码执行敏感字面量扫描（vkey/query、客户端公网 IP、device_id/Set-Cookie、赋值型秘密、真实播放 URL 路径）：

- 真实客户端敏感命中：**0**。
- 已排除的协议常量/测试夹具：SSDP 组播 `239.255.255.250`、子网掩码 `255.255.255.192`、既有 `feature/cast` 单元测试的 mock 地址（`192.168.1.x` / `192.168.5.126`）与 mock URL `http://host/song.mp3?token=`。

## 5. 结论与边界

工程安全边界 **PASS**。本结论为静态审计 + 原型单测结果，不代表真机/局域网/中国大陆网络实测；真实电视歌词会话的局域网部署安全仍需真机环境验收（见 `k6-21-tv-lyrics-architecture.zh-CN.md`）。
