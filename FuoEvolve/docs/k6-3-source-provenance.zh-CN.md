# K6.3 13 个社区音源来源取证总报告

> 取证日期：2026-12-16  
> 项目：FuoEvolve  
> 工作分支：`work/android-community-discovery`  
> 基线提交：`45691bee2eab38e01ce138683229cdf5be67b20f`  
> 性质：来源取证与风险复核，**不等于可播放、已授权或可默认启用**。

## 1. 取证口径

### 1.1 证据分级

| 级别 | 含义 | 是否可作为授权依据 |
|---|---|---|
| 原作者仓库 / 正式发布页 | 能确认维护者与发布关系 | 仍须核对脚本版本、SHA、脚本级许可 |
| 第三方镜像 | 聚合站、伞兵仓库、加速链接、网盘 | **否** |
| 教程引用 | CSDN、博客、文库中的文件名或导入步骤 | **否** |
| 脚本头注释 | 只能证明“文件自己这么写” | **否**，不能替代许可证 |
| 未找到 | 无原作者、无稳定版本、无可核对 SHA | 如实记 `SOURCE_NOT_FOUND` |

### 1.2 硬性边界

- 不执行任何第三方脚本。
- 不进行真实音乐搜索、URL 解析或播放。
- 不把镜像仓库、网盘、教程里的文件名当成原作者发布。
- 不把仓库根 `LICENSE` 自动等同于第三方脚本许可证。
- 不伪造版本、SHA 或授权；未取得字节的候选不填 SHA。
- 所有凭据与卡密在报告中脱敏，只记录变量名和长度。

### 1.3 已取得字节的 8 份本地证据

字节只放在审计工作目录，不入库；SHA 由本地原始字节计算。

| 候选 | 版本（脚本头） | 字节数 | SHA256 |
|---|---|---:|---|
| 长青 | v1.2.0（二改修复版） | 44,876 | `48d5fed8b46344e9298d55427382ce573485a264a2ae287ed829e2f2548223e8` |
| 星澜 | v4.0.2 | 74,386 | `d186346cec8f813dc447bebcc4d5a29a5ad41f62c90102edb196d67cc870eaf2` |
| 全豆要（qdy） | 9.3 93特供版 DeepSeek优化 | 31,090 | `213f73232562b528826dd97601e74212b517014e06fd614b28d8d8aa0dda400c` |
| LX-玉宁熙 | v1.2.5 | 144,621 | `5dd4752c16c17f7bab45dccf87dcd3f3c2a6e251e62bad68bde9554bfd275f79` |
| 溯音 | v1 | 17,656 | `d10c9c28823b5c2ce4e3fef3b25b8ff16d2d165bd0883e2b866900ef7c0dc0ee` |
| 音乐下载器 V6 | 6 | 1,822,744 | `4c3db594211ec21b9f7acd226eeb295752e146f3527617c85448540072b46b05` |
| 忆音 | v1 | 1,498 | `84de7276c0180d8ad8dd778f521a37bbed6a6fd9ccd7287cb476bda04a760812` |
| Fish-Music | 1.9.0 | 639,619 | `a711e152c4f28c32fd46b38839a70f476e0b669905773a90e2ce63246136af47` |

## 2. 13 项逐项取证

| # | 候选 | 作者 / 维护者线索 | 原始来源与证据类型 | 版本 / SHA | 授权 | 关键风险与结论 |
|---|---|---|---|---|---|---|
| 1 | 长青 | 脚本头：作者不愿透露姓名；公众号“元力菌”；`pdone` README 记为“长青SVIP音源 by 元力菌” | `pdone/lx-music-source` 明确写“内容源于网络”，是镜像；`13413.kstore.vip/lxmusic/changqing.json` 为更新端点；未找到原作者仓库 | v1.2.0；SHA 见上表 | 无脚本级 LICENSE | 二改 + `_0x` 混淆 + 会员绕过；`STATIC_BLOCKED` |
| 2 | 星澜 | 脚本头：星澜团队；`lick563/Xinglan-aggregate-sound-sources` README 自述基于墨澜二改 | 上游仓库存在，README/徽章写 MIT；脚本头 `@homepage` 仍是 `github.com/your-repo/StellarWave` 占位符，v4.0.2 未与仓库发布版核对 | v4.0.2；SHA 见上表 | 仓库级 MIT 不等于该 v4.0.2 字节授权 | 卡密、3 处内嵌凭据、XHR、14 个未审查域名；`STATIC_BLOCKED` |
| 3 | 元力菌 | 仅从长青镜像 README/脚本头得到公众号线索 | 未找到原作者仓库、原始发布页或可校验发布；Gitee/GitHub 搜索只见聚合仓库 | 无字节，不填 SHA | 无 | `SOURCE_NOT_FOUND` |
| 4 | 念心 | Gitee 用户 `nianxinxz1` 存在，但不能证明与音源脚本的发布关系 | 镜像 commit 出现 `念心音源 v1.0.0.js`，台账记录 v1.0.2；版本不一致，且均为聚合仓库 | 无字节，不填 SHA | 无 | `SOURCE_NOT_FOUND`；不得用 v1.0.0 对照 v1.0.2 |
| 5 | 全豆要（qdy） | 脚本头：全豆要 + Gemini/Toskysun/TZB679 兼容性处理 | `pdone/lx-music-source`、`guoyue2010/lxmusic-`、`Macrohard0001/lx-ikun-music-sources` 均有条目，均为聚合/镜像 | 9.3 特供版；SHA 见上表 | 无脚本级 LICENSE | 会员绕过；脚本含硬编码第三方 API Key（值不输出）；12 个未审域名含裸 IP；`STATIC_BLOCKED` |
| 6 | LX-玉宁熙 | 脚本头：ynx(2363768762)；`pdone` README 记为 `lx-玉宁熙-Pro by ynx` | 镜像引用 `gitee.com/Myn_1/Mao_Yuna/raw/MYN_update/lx-music/lx-玉宁熙.js`，但 Gitee 页面访问 403，无法核对作者与许可 | v1.2.5；SHA 见上表 | 无 | 1,757 个十六进制字符串表 + 控制流扁平化；`STATIC_BLOCKED` |
| 7 | 墨澜音乐源 | `baiji6/molanyinyueyuan` README 作者白姬9527；`306026185` 为 fork | **找到疑似原作者仓库**：`baiji6/molanyinyueyuan`，仓库有 MIT LICENSE，文件列表到 v2.4.0；台账 v2.3.6 未与该仓库字节核对 | 台账 v2.3.6；本地无字节，不填 SHA | 仓库 MIT；脚本级授权未确认 | 历史原地址 404；需 K6.4 下载 v2.3.6 对 SHA、审脚本头；当前维持 `SOURCE_NOT_FOUND` |
| 8 | 星海音乐源 | `pdone` README：星海音乐源 by 万去了了 / 科学大魔王；GitHub Topics 出现 `cdyUuu/lx-music-xinghai-source` 线索 | 原地址 404；已见条目多在镜像；卡密机制在多处聚合 README 中被描述为付费获取 | 无字节，不填 SHA | 无 | `SOURCE_NOT_FOUND`；卡密机制不能用“删掉几行”视为合规 |
| 9 | 溯音 | 脚本头：竹佀；`pdone` README 记为“溯音音源 by 竹佀” | 未找到作者发布页；`pdone` 与聚合镜像只提供导入链接 | v1；SHA 见上表 | 无 | 硬编码 `QQ_API_KEY`（值不输出）；2 个未审域名；`STATIC_BLOCKED` |
| 10 | 音乐下载器 V6 | 脚本头 `@author unknown`；`@repository github.com/lxmusics/lx-music-api-server` | 该 repository 当前 GitHub 404；文件只出现在聚合镜像；1.82MB 大型混淆脚本 | 6；SHA 见上表 | 无 | K6.3 完整扫描发现 59,199 处 `_0x`、2 处会员绕过、8 个不可信域名片段；`STATIC_BLOCKED` |
| 11 | 忆音 | 脚本头：竹佀＆玥然OvO；聚合镜像记录“忆音音源 v1.js” | 未找到原作者发布页；域名 `music.3e0.cn` 独立审查见专项报告 | v1；SHA 见上表 | 无 | 仅 `musicUrl`，域名未获授权确认；`STATIC_NEEDS_REVIEW` |
| 12 | 统一音乐源 | 未找到可验证作者 | 只见 CSDN/聚合仓库文件名，不能确认原作者、版本或发布页 | 无字节，不填 SHA | 无 | `SOURCE_NOT_FOUND` |
| 13 | Fish-Music | 脚本头：大鱼吃小鱼；`pdone` README 记为 `fish_music by 大鱼吃小鱼` | `@homepage` 指向 LX Music 客户端仓库，不是音源作者仓库；文件由镜像分发 | 1.9.0；SHA 见上表 | 无 | 47,587 处 `_0x` 混淆；3 个未审域名；`STATIC_BLOCKED` |

## 3. 证据来源清单

| 来源 | 类型 | 本次用途 |
|---|---|---|
| `github.com/pdone/lx-music-source/blob/main/README.md` | 第三方镜像 README | 作者线索；原文“内容源于网络”；各音源导入链接 |
| `github.com/guoyue2010/lxmusic-` | 第三方聚合仓库 | README 明示音源仅测试、24H 删除缓存、付费源禁止二次转发卡密；不能作为授权 |
| `github.com/Macrohard0001/lx-ikun-music-sources@38c602d` | 第三方聚合 commit | 忆音 v1、全豆要多版本、音乐下载器 v6 等文件名证据 |
| `github.com/baiji6/molanyinyueyuan` | 疑似原作者仓库 | 墨澜 MIT、版本到 v2.4.0；仍需脚本级与 SHA 核对 |
| `github.com/306026185/molanyinyueyuan` | fork | 证实 baiji6 为上游；自身落后 1 commit |
| `github.com/lick563/Xinglan-aggregate-sound-sources` | 疑似原作者仓库 | 星澜 MIT 声明、基于墨澜二改、版本 v4.0.0；与本地 v4.0.2 不一致 |
| `gitee.com/Myn_1/Mao_Yuna` | 镜像引用地址 | 当前 403，无法完成玉宁熙作者与许可核对 |
| `github.com/lxmusics/lx-music-api-server` | 脚本头声明地址 | 当前 404，V6 无上游可核对 |
| 本地 8 份 `.js` 字节 | 审计字节 | 版本头、字节数、SHA256、静态风险；不执行 |

## 4. 取证结论

- 8 份有字节，5 份无字节；无字节候选一律不填 SHA、不推断版本。
- 能确认“疑似原作者仓库”的只有墨澜、星澜两项，但都**未完成版本/SHA/脚本级许可闭环**。
- 长青、全豆要、溯音、玉宁熙、Fish-Music 有作者线索但无原作者发布链。
- 元力菌、念心、星海、统一音乐源仍未找到可验证原始发布；保持 `SOURCE_NOT_FOUND`。
- V6 的 `@repository` 已 404，原作者为 unknown；K6.3 完整扫描已把“超限未审计”升级为实质静态阻断。
- 13 项均不得进入正式信任目录或运行时；`defaultExecutableIds()` 仍为空。
