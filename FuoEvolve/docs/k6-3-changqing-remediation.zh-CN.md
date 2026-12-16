# K6.3 长青 P0 整改与替代实现可行性报告

> 取证日期：2026-12-16  
> 基线提交：`45691bee2eab38e01ce138683229cdf5be67b20f`  
> 候选：长青 / `changqing`  
> 本地字节：44,876 B  
> SHA256：`48d5fed8b46344e9298d55427382ce573485a264a2ae287ed829e2f2548223e8`

## 1. P0 结论

**交付结论：`LEGAL_ALTERNATIVE_FEASIBLE`。**

含义：

- 未找到公开、未混淆、可核对 SHA 的长青上游版本；
- 不能复用当前字节里的会员绕过逻辑、混淆代码或硬编码端点；
- 可以在合法公开接口上实现“等价产品能力”（搜索、解析、播放），但不能承诺同曲库、同音质、同后端；
- 长青仍保留在产品接入目标中，等待后续重新取证或独立替代 Provider 验收。

## 2. 当前字节的可核验证据

| 项目 | 证据 |
|---|---|
| 脚本头 | `@name 长青SVIP音源(二改修复版)`；`@description 二改版`；`@version v1.2.0`；`@author 作者不愿透露姓名`；`@mail 微信公众号: 元力菌`；`@homepage TZB679` |
| 更新地址 | `https://13413.kstore.vip/lxmusic/changqing.json`（脚本头声明） |
| 来源性质 | `pdone/lx-music-source` README 明确“内容源于网络”；只提供导入链接，不是作者仓库 |
| 静态命中 | `membership-bypass`、`obfuscated`、`undeclared-host`；另有 219 个 `'0x…'` 字符串表常量 + 控制流扁平化 IIFE |
| 未审域名 | `13413.kstore.vip` |
| 许可证 | 无脚本级 LICENSE；仓库根许可不可借用 |

## 3. 会员绕过相关逻辑的定位边界

本次只做静态读取，不执行脚本。能直接定位的文案证据是：

- 脚本名含 `SVIP`；
- 更新端点位于 `kstore.vip`；
- 静态策略命中 `membership-bypass` 规则；
- 脚本整体使用字符串表 + 控制流扁平化，运行时字符串还原前无法逐句证明业务含义。

因此只能得出保守结论：**存在未被澄清的会员/付费权益风险，不能把“只是名字叫 SVIP”当作安全证明。**  
在混淆未解除、上游未确认之前，不继续反混淆复用，也不把疑似绕过逻辑复制到新实现。

## 4. 上游合规版本调查

| 调查项 | 结果 |
|---|---|
| 原作者仓库 | 未找到。仅有公众号“元力菌”、TZB679 等线索 |
| 正式发布页 | 未找到；只见聚合站的 `changqing/latest.js` 与加速链接 |
| 未混淆维护版 | 未找到。已知字节是“二改修复版”且高度混淆 |
| 可校验 SHA 的上游发布 | 无 |
| 脚本级 LICENSE / 书面授权 | 无 |
| 版本一致性 | 本地 v1.2.0 与镜像“latest”无法确认同字节 |
| 上游是否仍在维护 | 无法确认；聚合站有更新记录，但不是作者维护证据 |

结论：`UPSTREAM_CLEAN_VERSION_FOUND = false`，`UPSTREAM_REMEDIATION_REQUIRED` 暂时不可执行——没有可联系、可核对的上游发布主体。

## 5. 合法替代实现可行性

### 5.1 已有可复用基础

| 能力 | 现状 | 证据 |
|---|---|---|
| 多 Provider 并行搜索 | 已有：`SearchFeature.kt` 使用 `async/awaitAll` 并发查询，单源 12s、总 25s 超时，失败源单独降级 | `feature/search/src/commonMain/kotlin/org/feelUown/mobile/SearchFeature.kt` |
| 合规默认 Provider | Jamendo 已有搜索、URL 重取、播放载荷，且已是默认启用候选 | `docs/source-readiness-audit.zh-CN.md` |
| 逐曲许可判断 | 已有 `TrackLicense` 与下载门控；下载不得把个人非商业当授权 | `docs/personal-download-license-audit.zh-CN.md` |
| 用户关闭不被覆盖 | K6.2.3 / K6.2.3.1 已落盘意图字段与迁移矩阵 | `docs/k6-2-3-1-snapshot-migration-and-share-chain.zh-CN.md` |
| 安全更新 | SourceUpdate 已有 `allowedHosts`、SHA、Ed25519、1MB 策略与静态扫描 | `provider/sourceupdate` |

### 5.2 可行路线

1. **独立 Provider 路线（推荐）**  
   只使用有明确公开许可或用户自有授权的 API，例如 Jamendo CC 目录、用户自建 Navidrome/Subsonic、后续补齐许可证据的 CC 聚合源。  
   不读取、不迁移长青脚本里的任何字符串、接口拼装或会员判定逻辑。

2. **上游配合路线（条件性）**  
   若未来找到原作者且能提供未混淆版本、明确 LICENSE、无会员/付费/登录/DRM 绕过、固定版本 SHA，再按 K6.4 重新取证。  
   在此之前不接触现有字节中的绕过逻辑。

3. **纯镜像路线（禁止）**  
   直接导入 `pdone`、海棠、Macrohard0001 等镜像的 latest 文件，或把仓库根 MIT 当作脚本许可，均不可接受。

### 5.3 现实边界

- 合法公开曲库无法保证与长青聚合的中文流行曲库、VIP 音质一一对应；
- Internet Archive 在既有 K0 记录中直连失败，不能作为“默认可用”替代；
- Jamendo 多为 CC BY-NC-ND，适合个人收听，不等于下载/再分发授权；
- 任何替代 Provider 仍需走完整准入链，不能跳过真实搜索/解析/音频/播放与设备验证。

## 6. 整改路线（按阶段）

| 阶段 | 必须完成 | 通过条件 |
|---|---|---|
| K6.4 | 二次上游取证；若仍无上游，则定义独立 Provider 接口契约与许可来源 | 有原作者/许可/SHA，或有明确合法 API 与授权说明 |
| K6.5 | 隔离 Runtime 加载、真实搜索/解析/音频验证；补全域名独立审查 | 全部证据进入 `AdmissionRecord`，仍不默认启用 |
| K6.6 | 设备验证、kill-switch、故障回退、用户意图兼容后按灰度启用 | 满足 `AdmissionPolicy` 的 `DEFAULT_ELIGIBLE` 全量证据 |

## 7. 禁止事项复核

本阶段没有、也不会：

- 保留或复用会员绕过代码；
- 绕过付费、登录、卡密或技术措施；
- 使用其他用户凭据；
- 把硬编码 API Key 复制到新实现；
- 用混淆隐藏风险；
- 因脚本可加载就标记为可用或默认启用。

## 8. 最终判定

长青产品目标保留；当前字节继续保持 `STATIC_BLOCKED` 与隔离。  
**合规路径为独立合法替代实现，而非复用现有长青脚本。**
