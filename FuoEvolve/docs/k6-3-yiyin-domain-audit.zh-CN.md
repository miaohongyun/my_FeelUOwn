# K6.3 忆音 `music.3e0.cn` 独立域名审查报告

> 取证日期：2026-12-16 15:15:10（GMT+8）  
> 基线提交：`45691bee2eab38e01ce138683229cdf5be67b20f`  
> 候选：忆音 / `yiyin`，SHA256 `84de7276c0180d8ad8dd778f521a37bbed6a6fd9ccd7287cb476bda04a760812`  
> 审查方式：DNS/WHOIS/HTTP 头 + 脚本静态文本逐项对照；**未执行脚本、未解析真实音乐地址、未播放**。

## 1. 结论

**域名独立审查未完成，维持 `STATIC_NEEDS_REVIEW`，不得加入默认执行列表。**

原因不是发现了恶意行为，而是：

1. 域名实际控制器无法确认（WHOIS 隐私保护 + CDN 隐藏源站）；
2. 没有原作者仓库、正式发布页或脚本级 LICENSE；
3. HTTP 头返回 `522 Origin Connection Time-out`，无法确认重定向、响应内容与服务端依赖；
4. 脚本作者声明与聚合镜像名称不一致，不能证明域名由脚本作者控制。

## 2. DNS 证据

```text
music.3e0.cn -> music.3e0.cn.a1.initqq.com
111.32.210.73
111.32.210.74
111.32.210.75
111.32.210.72
```

解释：

- 业务域名 `3e0.cn` 的主机记录 CNAME 到 `a1.initqq.com` 体系；
- 多 IP 指向阿里云/ESA CDN 边缘节点；
- CNAME 说明 `music.3e0.cn` 不是自建源站直连，源站被 CDN 隐藏。

## 3. WHOIS / 注册证据

### `3e0.cn`

| 项目 | 值 |
|---|---|
| 注册时间 | 2024-10-10 |
| 到期时间 | 2027-10-10 |
| 状态 | ok |
| 注册商 | 阿里云计算有限公司（万网） |
| NS | `dns13.hichina.com`、`dns14.hichina.com` |
| 注册人 | WHOIS 隐私保护 |
| DNSSEC | unsigned |

### `initqq.com`

| 项目 | 值 |
|---|---|
| 注册时间 | 2024-04-02 |
| 到期时间 | 2028-04-02 |
| 更新时间 | 2026-09-24 |
| 状态 | client transfer prohibited |
| 注册商 | Alibaba Cloud Computing Ltd. d/b/a HiChina |
| 地区 | 上海市 / CN |
| NS | `ns1/ns2.alibabadns.cn`、`ns1/ns2.alibabadns.com` |

### 证据有效性说明

- `rdap.org/domain/3e0.cn` 返回“无可用 RDAP 服务”，不能作为证据；
- `rdap.cn/domain/3e0.cn` 实际返回的是 `rdap.cn` 自身信息，**不是** `3e0.cn`，已排除；
- 本报告只采用 `whois.com/whois/3e0.cn` 与可直接读取的 DNS 结果。

## 4. HTTP 头证据

```text
GET/HEAD https://music.3e0.cn/
HTTP/1.1 522 Origin Connection Time-out
Server: ESA
Set-Cookie: acw_tc=...
Set-Cookie: cdn_sec_tc=...
proxy-status: esa; error=connection_timeout; detail=os_error
via: ens-cache23.cn7305[...]
x-site-cache-status: DYNAMIC
```

结论：

- 可确认域名由 ESA/CDN 接入；
- 取证时源站连接超时，不能确认服务用途、响应体、重定向链与第三方依赖；
- 不能把“域名可访问”误解为“安全”或“已授权”。

## 5. 脚本请求逻辑逐项对照

脚本全文仅 1,498 B，关键请求构造函数为：

```javascript
return `https://music.3e0.cn/?server=${platform}&type=url&id=${songId}`
```

| 审查项 | 脚本事实 | 域名证据 | 风险判断 |
|---|---|---|---|
| 主机 | 固定 `music.3e0.cn` | CNAME 到 `a1.initqq.com`，CDN 多 IP | 固定主机，未发现脚本可传入任意域名 |
| 路径 | `/` | 522，未确认 | 无法确认服务端是否代理到第三方 |
| 参数 | `server=tencent\|netease`，`type=url`，`id=songId` | 未验证 | `id` 来自曲目元数据，不是用户任意 URL |
| 方法 | 仅返回 URL 字符串，不调用 `lx.request` | 未确认客户端后续行为 | SSRF 入口很窄，但重定向与返回 URL 仍未验证 |
| 凭据 | 脚本无 token/cookie/登录逻辑 | WHOIS 无法确认服务端是否要求 | 未发现客户端侧凭据风险；服务端状态未知 |
| 会员/付费 | 脚本头声明“支持Q音网易320k” | 无授权声明 | 不能以 320k 声明推断合法授权 |
| 第三方依赖 | 无 `require`、无 `import`、无 WebSocket | 无法确认服务端依赖 | 客户端侧未见外部依赖 |
| 动作范围 | 仅 `musicUrl` | 无搜索/解析动作 | 即使可用也不满足完整 Provider 能力 |

## 6. SSRF 与网络边界评估

- **脚本层**：URL 主机固定，参数来自 `musicInfo.songmid || musicInfo.id`，没有用户可控制的 scheme/host；未见 SSRF 直传入口。
- **运行时层**：脚本返回 URL 给宿主，真正发起请求的是播放器/Gateway；服务端是否 302 到内网或任意外网，当前因 522 无法确认。
- **策略层**：不因固定主机就加入白名单；独立审查目录仍为空，必须维持未知域名的阻断/待审语义。
- **结论**：客户端 SSRF 面较小，但服务端重定向与依赖未验证，不能判安全通过。

## 7. 授权与来源缺口

| 项目 | 结果 |
|---|---|
| 原作者 | 脚本头写“竹佀＆玥然OvO”；聚合镜像只写“忆音音源 v1.js” |
| 原始仓库 | 未找到 |
| 正式发布页 | 未找到 |
| LICENSE | 无 |
| 域名控制者 | 注册人隐私保护，CDN 隐藏源站，无法确认与作者关系 |
| 版本一致性 | 本地 v1 与聚合文件名 v1 无法做 SHA 对照 |

## 8. 准入决定

```text
当前：STATIC_NEEDS_REVIEW
不得进入：RUNTIME_COMPATIBLE / REAL_* / DEFAULT_ELIGIBLE
```

解除条件：

1. 找到原作者发布页与脚本级许可；
2. 确认 `3e0.cn` 或 `music.3e0.cn` 实际控制者与授权范围；
3. 在可控环境下确认响应、重定向、第三方依赖与凭据要求；
4. 补齐 search/resolve 能力或明确只作为 URL 辅助源；
5. 独立复核后按 `AdmissionPolicy` 逐级推进。

本次不执行脚本、不发真实音乐请求、不播放，所有结论仅基于上述静态与域名证据。
