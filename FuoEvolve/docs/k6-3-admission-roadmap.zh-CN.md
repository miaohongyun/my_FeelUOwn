# K6.3 13 项准入矩阵与后续阶段依赖

> 取证日期：2026-12-16  
> 基线提交：`45691bee2eab38e01ce138683229cdf5be67b20f`  
> 工作分支：`work/android-community-discovery`  
> 说明：本矩阵是 K6.3 的准入建议与路线图，**不是批准记录**。
>
> K6.4 回填：跨 Provider 播放失败自动切换与 Provider 健康状态已在 K6.4 实现，详见 `docs/k6-4-playback-failover.zh-CN.md`；本文第 5、7 节对应表述保留为 K6.3 历史结论。

## 1. 准入总览

| 状态 | 数量 | 候选 |
|---|---:|---|
| `STATIC_BLOCKED` | 7 | 长青、星澜、全豆要、LX-玉宁熙、溯音、Fish-Music、音乐下载器 V6 |
| `STATIC_NEEDS_REVIEW` | 1 | 忆音 |
| `SOURCE_NOT_FOUND` | 5 | 元力菌、念心、墨澜、星海、统一音乐源 |
| `DEFAULT_ELIGIBLE` | 0 | 全部候选均不具备 |

V6 是 K6.3 唯一状态变化的候选：从 `STATIC_NEEDS_REVIEW` 升级为 `STATIC_BLOCKED`，依据是 100% 覆盖的完整扫描证据，而不是因为文件大。

## 2. 13 项接入路线矩阵

| 候选 | 原始来源 | 版本 | SHA256 | 授权 | 静态安全 | 网络域名 | Runtime | 搜索/解析/播放 | 默认启用 | 替代实现 |
|---|---|---|---|---|---|---|---|---|---|---|
| 长青 | 公众号元力菌线索；仅镜像 | v1.2.0 | `48d5fed8…223e8`（完整值见来源报告） | 无脚本级许可 | BLOCKED：SVIP + 混淆 | 未审 `13413.kstore.vip` | 未执行 | 未验证 | 暂不授予 | 中：合法公开接口独立 Provider |
| 星澜 | `lick563/Xinglan-aggregate-sound-sources` 疑似上游 | v4.0.2 | `d186346c…70eaf2` | 仓库 MIT；版本字节未核对 | BLOCKED：卡密 + 3 凭据 + XHR | 14 个未审域名含裸 IP | 未执行 | 未验证 | 暂不授予 | 中：须上游提供无卡密/无凭据版本或重写 |
| 元力菌 | 无原作者仓库 | 无 | 无 | 无 | SOURCE_NOT_FOUND | 未审 | 未执行 | 未验证 | 暂不授予 | 高：先补来源 |
| 念心 | Gitee 用户线索；镜像 v1.0.0 ≠ 台账 v1.0.2 | 无 | 无 | 无 | SOURCE_NOT_FOUND | 未审 | 未执行 | 未验证 | 暂不授予 | 高：先补版本与 SHA |
| 全豆要（qdy） | 镜像聚合 | 9.3 特供版 | `213f7323…0400c` | 无 | BLOCKED：会员绕过 + 硬编码 Key | 12 个未审域名含裸 IP | 未执行 | 未验证 | 暂不授予 | 中：重写合法后端链 |
| LX-玉宁熙 | `ynx`；Gitee 镜像引用 403 | v1.2.5 | `5dd4752c…75f79` | 无 | BLOCKED：字符串表 + 控制流扁平化 | 域名运行时还原，不可枚举 | 未执行 | 未验证 | 暂不授予 | 中：上游未混淆版或重写 |
| 墨澜 | `baiji6/molanyinyueyuan` 疑似上游 | 台账 v2.3.6；未核对 | 无 | 仓库 MIT；脚本级未确认 | SOURCE_NOT_FOUND | 未审 | 未执行 | 未验证 | 暂不授予 | 中：先下载 v2.3.6 核 SHA |
| 星海 | 万去了了 / 科学大魔王线索；原地址 404 | 无 | 无 | 无 | SOURCE_NOT_FOUND | 卡密机制未核实 | 未执行 | 未验证 | 暂不授予 | 高：先补作者与卡密处置 |
| 溯音 | 竹佀；仅镜像 | v1 | `d10c9c28…0c0ee` | 无 | BLOCKED：硬编码 API Key | 2 个未审域名 | 未执行 | 未验证 | 暂不授予 | 中：不得内嵌 Key，须重写 |
| V6 | `@repository` 404；作者 unknown | 6 | `4c3db594…46b05` | 无 | BLOCKED：100% 扫描，59,199 混淆 + 2 会员风险 | 8 个片段，不可信 | 未执行 | 未验证 | 暂不授予 | 高：无可用上游 |
| 忆音 | 竹佀＆玥然OvO；无发布页 | v1 | `84de7276…60812` | 无 | NEEDS_REVIEW：仅域名缺口 | `music.3e0.cn` 控制者不明 | 未执行 | 仅 `musicUrl` | 暂不授予 | 中：补域名授权与能力 |
| 统一音乐源 | 无 | 无 | 无 | 无 | SOURCE_NOT_FOUND | 未审 | 未执行 | 未验证 | 暂不授予 | 高：先补来源 |
| Fish-Music | 大鱼吃小鱼；`@homepage` 指向客户端仓库 | 1.9.0 | `a711e152…af47` | 无 | BLOCKED：47,587 处 `_0x` | 3 个未审域名 | 未执行 | 未验证 | 暂不授予 | 高：无未混淆版本 |

## 3. 六个 BLOCKED 候选的独立整改路线

| 候选 | 上游维护 | 无混淆版 | 无会员绕过版 | 无硬编码凭据版 | 合法公开接口 | 独立替代 | 需要上游 | 当前可行路径 |
|---|---|---|---|---|---|---|---|---|
| 长青 | 无法确认 | 未找到 | 未找到 | 未见凭据命中 | Jamendo / 用户自建库可用 | 可行 | 是（若复用原功能） | `LEGAL_ALTERNATIVE_FEASIBLE`：写独立 Provider，不复用 SVIP 逻辑 |
| 星澜 | 有疑似仓库，v4.0.0 ≠ 本地 v4.0.2 | 未找到对应字节 | 未找到；脚本含卡密与凭据 | 否，3 处内嵌凭据 | 有条件 | 可行 | 是（若要原有后端） | 要求上游发布无卡密/无凭据/可核对 SHA 版本；否则重写 |
| 全豆要 | 仅镜像维护 | 有“TSS解密版”教程线索，非授权源 | 否，命中会员绕过 | 否，含第三方 Key | 有条件 | 可行 | 是（若复用后端链） | 不复用镜像；以合法后端重写聚合与回退 |
| LX-玉宁熙 | 作者线索 ynx；Gitee 403 | 未找到 | 未见会员绕过命中 | 配置区 Key 为空，但依赖第三方接口 | 有条件 | 可行 | 是 | 等待可访问上游与 MIT/授权；否则重写 |
| 溯音 | 作者竹佀；无发布页 | 未找到 | 未见会员绕过命中 | 否，硬编码 Key | 有条件 | 可行 | 是 | 禁止内嵌 Key；只允许自有授权独立实现 |
| Fish-Music | 作者线索；无作者仓库 | 未找到，47,587 处 `_0x` | 未确认 | 未确认 | 有条件 | 可行但成本高 | 是 | 不做反混淆复用；重新取证或放弃该字节 |

共同要求：任何“无会员绕过版本”都必须是上游明确发布的完整版本，不能由我们删除几行后自行宣称合规；任何公开接口仍需逐项核对许可、服务条款、目标网络与逐曲许可。

## 4. 默认启用生成规则（K6.6 目标）

最终名单必须由以下规则生成，而不是人工把候选改成 `DEFAULT_ELIGIBLE`：

```text
defaultExecutableIds =
  AdmissionPolicy 全链通过的候选
  ∩ 用户未显式关闭的候选
  ∩ 新来源未违反“用户自定义集合不擅增”规则的候选
  ∩ 平台与 kill-switch 验证通过的候选
```

必须满足：

1. 原始来源可验证，不是镜像；
2. SHA 与台账一致；
3. 脚本级 LICENSE 或明确授权；
4. 完整静态扫描通过，无实质 BLOCK；
5. 所有网络域名完成独立审查；
6. 隔离 Runtime 加载通过；
7. 真实搜索 / URL 解析 / 音频响应 / 真实播放全部通过；
8. 中国大陆目标网络与设备验证通过；
9. 具备逐源 kill-switch、故障跳过与回退；
10. 用户显式关闭的来源永不自动恢复；
11. 用户自定义音源集合不被升级或远端清单擅自扩大。

当前 13 项均不满足第 2–10 条中的多项，`defaultExecutableIds()` 保持为空。

## 5. 架构能力评估

| 能力 | 现状 | 判断 |
|---|---|---|
| 多 Provider 并行搜索 | `SearchFeature.kt` 使用 `async/awaitAll`，逐源 12s、总 25s 超时 | 已具备 |
| 搜索超时与取消 | `withTimeout`、`TimeoutCancellationException`、`CancellationException` 分别处理 | 已具备 |
| 失败来源自动跳过 | 单源失败生成空结果并继续合并其他源 | 已具备 |
| 统一播放地址解析 | `ResolvedPlaybackSource` / `ResolvedPlaybackSourceAwareEngine` 存在 | 部分具备 |
| 播放失败自动切换候选来源 | K6.3 未发现；K6.4 已实现 `CrossProviderPlaybackFailover` | K6.3 缺口，K6.4 补齐 |
| 音源健康状态与故障隔离 | K6.3 未发现；K6.4 已实现 `ProviderHealthTracker` 与冷却窗口 | K6.3 缺口，K6.4 补齐 |
| 新来源安全更新 | SourceUpdate 有签名、SHA、域名审计、静态策略；社区源仍隔离 | 已具备基础，社区源不可用 |
| 普通用户无需导入脚本 | Jamendo 等默认 Provider 已存在；社区脚本仍需审计且不默认安装 | 部分具备 |
| 合格来源默认启用 | `DefaultEligibilityEvaluator` 与策略已实现，但合格集合为空 | 框架具备，暂无候选 |
| 用户手动关闭后不被自动开启 | K6.2.3 / K6.2.3.1 已落盘意图字段、迁移矩阵与分享链接边界 | 已具备 |

## 6. 阶段依赖

### K6.4：来源与实现可用性

前置：K6.3 的取证、V6 完整扫描、忆音域名审查。  
必须完成：

- 5 个 `SOURCE_NOT_FOUND` 候选的二次原作者取证；
- 墨澜 / 星澜的版本、SHA、脚本级许可闭环；
- 长青独立 Provider 契约与合法 API 授权说明；
- 对每个 candidate 建立“可审计替代实现”或“等待上游”的明确分支。

### K6.5：隔离运行与真实链路

前置：K6.4 产出至少一个无实质 BLOCK、域名已审、授权明确的字节或独立 Provider。  
必须完成：

- 隔离 Runtime 兼容；
- 真实搜索 / URL 解析 / 音频响应；
- 播放失败切换与健康状态模型；
- 全部证据写入 `AdmissionRecord`。

### K6.6：默认启用与灰度

前置：K6.5 全链通过 + 平台设备验证 + kill-switch。  
必须完成：

- 由规则生成默认名单，不手工加白；
- 用户关闭 / 自定义集合兼容矩阵；
- 灰度与回滚；
- 默认启用后仍保留逐源关闭入口。

## 7. 本阶段未解决问题

1. 5 个候选没有可验证原作者或发布页。
2. 墨澜、星澜只有疑似上游，版本与本地台账不一致。
3. 忆音域名控制者与服务端重定向未确认。
4. V6 完整扫描发现实质风险，且无上游可整改。
5. 跨 Provider 播放失败自动切换、健康评分与冷却窗口在 K6.3 尚未实现；K6.4 已补齐，见专项报告。
6. 所有 13 项均未完成真实搜索、解析、音频响应与播放验证。

## 8. 测试与编译结果

### 8.1 实跑测试

| 模块 / 任务 | 类数 | 用例 | 失败 | 错误 |
|---|---:|---:|---:|---:|
| `shared:desktopTest` | 89 | 449 | 0 | 0 |
| `persistence:settings:desktopTest` | 1 | 6 | 0 | 0 |
| `feature:providercatalog:desktopTest` | 1 | 5 | 0 | 0 |
| `androidApp:testDebugUnitTest` | 8 | 34 | 0 | 0 |
| `provider:sourceupdate:desktopTest` | 31 | 242 | 0 | 0 |
| `provider:lxruntime:desktopTest` | 14 | 136 | 0 | 0 |
| `provider:lxruntime:testAndroidHostTest` | 12 | 124 | 0 | 0 |
| **合计** | **156** | **996** | **0** | **0** |

测试备注：第一次全量执行中，`LxTimerTest` 的 20 轮计时用例因时间窗口在第 11 轮观测到 2 个 timer（期望 3 个）偶发失败；该用例隔离重跑通过，随后完整全量重跑 996 用例全部通过。该用例与 K6.3 改动无关，未修改其断言。

### 8.2 编译

| 目标 | 结果 |
|---|---|
| `shared:compileAndroidMain` | 通过 |
| `androidApp:compileDebugKotlin` | 通过 |
| `shared:compileKotlinIosArm64` | 通过 |
| `shared:compileKotlinIosSimulatorArm64` | 通过 |
| `shared:compileTestKotlinIosArm64` | 通过 |
| `shared:compileTestKotlinIosSimulatorArm64` | 通过 |

当前 Windows 环境无 macOS，iOS 仅为 klib 编译通过，未做 framework link。

## 9. 提交记录

- 代码提交：`97ddbf17192773aa70fed392f5981a2c68b42a83`
- 文档提交：`605109da9d1adb007cb5348654f0dacb2784823a`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）

## 10. 安全结论

- 没有执行任何第三方脚本；
- 没有放宽全局脚本体积、Gateway、SSRF 或域名白名单；
- 没有把镜像、网盘、教程或仓库根 LICENSE 当作原作者脚本授权；
- 没有自动批准候选；
- 没有修改或合并 `master`；
- `defaultExecutableIds()` 仍为空。
