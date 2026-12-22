# K6.18 网络安全与局域网曲库

## 1. 目标与范围

任务 G 要求：验证 HTTPS 正常访问、局域网 HTTP 曲库、无效证书、过期证书、重定向、私有 IP/SSRF、DNS 异常、超时、断网重连；判断全局明文 HTTP 是否必要、能否收窄例外；并确保不关闭 TLS 校验、不绕过 SSRF 限制、不泄露 Token/Cookie/签名 URL。

**结论先行：静态审计 PASS（未关闭 TLS 校验、未信任用户 CA、未新增放宽域名、SSRF 策略与日志脱敏保持）；真机与受控测试服务器上的网络用例全部 BLOCKED/NOT_RUN。全局 `cleartextTrafficPermitted="true"` 仍为已知问题，本阶段未修改配置。**

## 2. 静态审计（PASS）

### 2.1 NetworkSecurityConfig

`androidApp/src/main/res/xml/network_security_config.xml` 现状（本阶段未改动）：

- `<base-config cleartextTrafficPermitted="true" />`：既有配置，用于支持用户自建局域网曲库（Navidrome / Alist / WebDAV 的 `http://IP:port` 直连）；
- `<domain-config cleartextTrafficPermitted="true">`：既有域名列表（网易云 `music.163.com`、`music.126.net`、`vod.126.net`、`163cn.tv`；QQ 音乐 `qqmusic.qq.com`、`c6.y.qq.com`、`tc.qq.com`、`qpic.y.qq.com`、`p.qpic.cn`、`y.gtimg.cn`、`url.cn`；B 站 `hdslb.com`、`bilivideo.com`、`bilivideo.cn`、`b23.tv`、`bili2233.cn`），未扩大范围；
- **未关闭 TLS 校验**：无 `<trust-anchors>` 覆盖，未信任用户 CA（无 `src="user"` / `src="raw"`），系统默认信任锚保持不变；
- Manifest 未设置 `android:usesCleartextTraffic="true"`，未设置 `debuggable`；
- `ReleaseConfigurationAuditTest.networkSecurityConfigKeepsSystemTrustAndDoesNotAddUserCertificates` 与 `manifestDoesNotEnableDebuggableReleaseFlags` 已固化上述约束（K6.18 回归通过）。

### 2.2 明文 HTTP 使用面

- 在线音源与社区来源接口以 HTTPS 为主；
- B 站播放地址在 `BilibiliContentProvider` 中主动将 `http://` 升级为 `https://`；
- Internet Archive 播放链路通过 `InternetArchiveUrlSecurity` 使用官方 HTTPS 下载地址，受控 GET 逐跳解析重定向（`followRedirects=false`），每一跳校验主机白名单（`archive.org` / `ia*.archive.org` 等）、路径、编码与音频扩展名，不接受任意主机或 IP 字面量；
- 局域网自建曲库由用户主动填写 `http://192.168.x.x:port`，属于产品功能；
- 投屏接收端 `AndroidCastStreamServer` 在局域网地址上提供 `http://lanIp:port/stream/...` 音频流，`AndroidLanHttp` 直连私有地址 socket；
- 历史 QQ 音乐 CDN 地址可能为 `http://`，已在既有域名列表中放行。

### 2.3 SSRF 与私有地址限制

- `LxNetworkPolicy.rejectionReason()`（`provider/lxruntime`）：
  - `allowedHosts` 为空时**拒绝一切网络请求**（安全边界，不可放宽）；
  - `dangerousTargetReason()` 拒绝 `localhost` / `*.localhost`、IPv6 字面量、私网/回环/保留 IPv4，并将 `127.1`、`0177.0.0.1`、`0x7f000001`、`2130706433` 等非标准写法归一化后判定，防止绕过；
  - 白名单必须命中声明域名（支持 `*.` 子域匹配与 IP 归一化比较）；
  - `CommunitySourceArchitectureTest` 断言 `http://192.168.1.1/` 必须被拒。
- `CandidateNetworkPolicy` 与 `MusicFreePluginPolicy` 同样在候选地址/插件请求路径上执行策略校验；
- 本阶段未修改上述策略，相关测试在 K6.18 回归中通过。

### 2.4 日志脱敏

- `SensitiveUrlLog.redact(raw)`：保留 `scheme://host[:port]/path`，移除 query/fragment/userinfo，路径截断 120 字符，非法 URL 返回 `<invalid-url>`；
- 已在 `FlacHttpTransport`、`InternetArchiveClient`、`LosslessEnhancer` 等 8 处日志调用替换；
- `SensitiveUrlLogTest` 5 项测试通过（K6.18 回归通过）；
- 未发现 Token/Cookie/签名 URL 被写入日志的已知路径（基于现有静态审计与测试）。

## 3. 全局明文 HTTP 是否必要与能否收窄

**现状判断**：

- 全局 `cleartextTrafficPermitted="true"` 不是为公网来源准备的，而是为局域网自建曲库（用户填写 `http://IP:port`）与局域网投屏流保留；
- Android `network-security-config` 的 `<domain-config>` 只能按域名配置，**不支持 IP 地址段（RFC1918）或通配 IP**，无法仅用 XML 把明文限制到局域网 IP 段；
- 因此直接关闭全局明文会导致局域网曲库与投屏功能回归，当前阶段不贸然关闭。

**收窄建议（后续专项评估，本阶段未实施）**：

1. 将 `<base-config cleartextTrafficPermitted="false">`，仅保留明确的公网域名例外；
2. 为局域网场景提供用户显式开关（如设置中「允许局域网 HTTP 连接」，默认关闭），开启后由应用层网络客户端对私网地址放行明文、对公网地址强制 HTTPS；
3. 在应用层网络客户端统一校验目标地址：公网仅 HTTPS，私网 HTTP 需用户开关；投屏流同样走该策略；
4. 该方案需要真机与局域网环境验收后才能替换现有配置，本轮因无真机/无局域网环境未实施，避免无验证改动。

**边界**：以上为建议，不改变本轮静态审计结论；不得把「建议收窄」写成「已收窄」。

## 4. 真机与受控网络用例结果

| 用例 | 要求 | 状态 | 说明 |
| --- | --- | --- | --- |
| G1-01 静态审计（配置/TLS/域名/SSRF/脱敏） | 通过 | **PASS** | 见第 2 节 |
| G1-02 真机 HTTPS 正常访问（音源接口/搜索） | 正常 | **BLOCKED** | 无真机与大陆网络 |
| G1-03 局域网 HTTP 曲库（Navidrome/Alist/WebDAV） | 可访问播放 | **BLOCKED** | 无真机与局域网环境 |
| G1-04 无效证书 | 拒绝并提示 | **BLOCKED** | 无真机与受控测试服务器 |
| G1-05 过期证书 | 拒绝并提示 | **BLOCKED** | 无真机与受控测试服务器 |
| G1-06 重定向（https→http、跨域、循环） | 按策略处理 | **BLOCKED** | 无真机与受控测试服务器；Internet Archive 受控 GET 有自动化测试 |
| G1-07 私有 IP/SSRF 真机验证 | 被拦截 | **BLOCKED** | 无真机；`LxNetworkPolicy` 自动化测试通过（逻辑层） |
| G1-08 DNS 解析异常 | 可理解提示 | **BLOCKED** | 无真机与受控网络 |
| G1-09 连接/读取超时 | 可理解提示 | **BLOCKED** | 无真机与受控网络；`ProviderNetwork` 配置 10s/30s 超时（静态） |
| G1-10 断网后重连恢复 | 可恢复 | **BLOCKED** | 无真机与受控网络 |
| G1-11 Token/Cookie/签名 URL 不泄露到日志/界面 | 不泄露 | **BLOCKED**（静态 PASS） | 静态审计与 5 项脱敏测试通过；真机日志未采集 |

## 5. 结论

| 项目 | 状态 |
| --- | --- |
| 网络安全静态审计 | **PASS** |
| 未关闭 TLS 校验 / 未信任用户 CA / 未新增放宽域名 | **PASS** |
| SSRF 限制与日志脱敏 | **PASS**（静态与自动化） |
| 真机 HTTPS/局域网 HTTP/证书/重定向/DNS/超时/断网重连 | **BLOCKED** |
| 全局明文 HTTP 收窄 | **未实施（建议已记录，需真机与局域网验收后评估）** |
| 网络安全验收 | **PARTIAL**（静态通过，真机未验证） |
