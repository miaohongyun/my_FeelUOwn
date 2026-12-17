# K6.4 多音源独立 Provider 实现总报告

> 阶段：K6.4
> 工作分支：`work/android-community-discovery`
> 基线提交：`80ccbfc7cebba4eb91a1629b170564a67c4e950f`
> 性质：真实工程实现与测试，不以审计报告替代代码交付。

## 1. 阶段目标与完成度

K6.4 的核心要求是先出现真实实现，再谈准入。本阶段完成三件事：

1. 新增 `ChangqingIndependentProvider` 生产模块，使用合法公开接口提供“开放曲库替代”能力；
2. 实现跨 Provider 播放候选、健康状态与有限故障切换，补齐 K6.3 的架构缺口；
3. 对星澜、墨澜做二次取证与完整静态审计，并对其余 10 个候选给出可复核路线矩阵。

分项结论：

| 任务 | 状态 | 证据 |
|---|---|---|
| A1 搜索结果统一来源标识 | 完成 | 统一 `MusicTrack` 标签、source/providerId 提取 |
| A2 播放候选管理 | 完成 | `PlaybackCandidate`、三级候选来源、去重与上限 |
| A3 播放失败自动切换 | 完成 | `CrossProviderPlaybackFailover`，primary 失败后才搜索 |
| A4 Provider 健康状态 | 完成 | `HEALTHY`/`DEGRADED`/`UNAVAILABLE`/`COOLDOWN` |
| A5 ≥9 类测试 | 完成 | 实际 11 类 failover 测试 |
| B 长青独立 Provider P0 | 完成工程实现 | 搜索、详情、URL 重取、Mock、opt-in 真实 API |
| C 星澜 / 墨澜独立调查 | 完成取证与审计 | 两项 100% 覆盖完整静态审计，均 BLOCKED |
| D 其余 10 项路线 | 完成 | 逐项二次检索与阻塞 / 替代路线 |
| E 工程接线 | 完成本阶段范围 | 新模块、Factory、ProviderComposition、播放端口与健康透传 |
| F 默认启用策略 | 保持关闭 | 13 候选与 changqing-independent 均不默认启用 |
| G 中国大陆与真机验证 | **未完成** | 仅桌面 `Proxy.NO_PROXY` 公开 API 证据 |
| H 全量测试与编译 | 见第 7 节 | 以最终实跑结果为准 |

## 2. 新增与修改的工程文件

### 2.1 新增模块

```text
provider/changqing/
├── build.gradle.kts
└── src/
    ├── commonMain/kotlin/org/feeluown/mobile/provider/changqing/
    │   ├── ChangqingOpenCatalogModels.kt
    │   ├── ChangqingOpenCatalogApi.kt
    │   └── ChangqingIndependentProvider.kt
    ├── commonTest/kotlin/org/feeluown/mobile/provider/changqing/
    │   └── ChangqingIndependentProviderTest.kt
    └── desktopTest/kotlin/org/feeluown/mobile/provider/changqing/
        └── ChangqingIndependentProviderRealApiTest.kt
```

### 2.2 新增播放能力

```text
feature/playback/src/commonMain/kotlin/org/feeluown/mobile/
├── PlaybackProviderHealth.kt
└── CrossProviderPlaybackFailover.kt

feature/playback/src/commonTest/kotlin/org/feeluown/mobile/
└── CrossProviderPlaybackFailoverTest.kt
```

### 2.3 修改的接线点

```text
settings.gradle.kts
shared/build.gradle.kts
shared/src/commonMain/kotlin/org/feeluown/mobile/ProviderComposition.kt
shared/src/commonMain/kotlin/org/feeluown/mobile/feature/playback/PlaybackFeatureBinding.kt
shared/src/commonTest/kotlin/org/feeluown/mobile/ChangqingIndependentProviderRegistrationTest.kt
feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackFeaturePorts.kt
feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackSmartReplacementPolicy.kt
feature/playback/src/commonMain/kotlin/org/feeluown/mobile/PlaybackFeatureOwner.kt
feature/playback/build.gradle.kts
provider/sourceupdate/src/commonMain/kotlin/org/feeluown/mobile/sourceupdate/CommunityAdmission.kt
provider/sourceupdate/src/commonMain/kotlin/org/feeluown/mobile/sourceupdate/CommunityDomainAudit.kt
provider/sourceupdate/src/commonTest/kotlin/org/feeluown/mobile/sourceupdate/CommunityAdmissionTest.kt
provider/sourceupdate/src/desktopTest/kotlin/org/feeluown/mobile/sourceupdate/K64CommunityAuditHarness.kt
```

`feature/playback/build.gradle.kts` 的修改是把边界检查的 provider 源码输入从目录级声明改为具体文件集合声明，避免 Gradle 将 `provider` 构建输出误判为该任务的隐式依赖。这不改变边界规则本身。

## 3. 架构关系

```text
SearchFeature
    └── ProviderRegistry / ProviderSearchRepository
            └── ChangqingIndependentProviderFactory
                    └── ChangqingOpenCatalogApi（Jamendo API v3.0）

PlaybackFeatureOwner
    ├── DefaultPlaybackProviderPort
    │       └── CrossProviderPlaybackFailover
    │             ├── ProviderHealthTracker
    │             └── PlaybackSmartReplacementPolicy（兼容门禁 / 评分）
    └── Engine error → 一次有限 failover → 原恢复策略

SourceUpdate / Audit
    ├── CompleteStaticAudit（K6.3 能力）
    └── K64CommunityAuditHarness（星澜 v4.0.1 / 墨澜 v2.3.6）
```

## 4. 默认启用与用户意图边界

- `ChangqingIndependentProviderFactory` 在生产 `factories(dynamic)` 中注册，解决“代码链路存在”；
- `changqing-independent` 不在 `DEFAULT_ENABLED_PROVIDER_IDS`，也不在 `DEFAULT_PROVIDER_ORDER_IDS`；
- 13 个历史候选仍由 `AdmissionPolicy` 约束，`defaultExecutableIds()` 为空；
- 用户显式关闭的来源不会因为新 Provider 注册或分享链接被静默恢复；
- failover 只使用当前已启用 Provider 集合，不把 `STATIC_BLOCKED` 来源拉回运行时。

## 5. 安全边界

- 未执行任何第三方脚本；
- 未复制长青历史脚本的混淆、会员绕过、SVIP、卡密或凭据逻辑；
- 未把仓库根 LICENSE 当脚本级授权；
- 未把镜像、教程、网盘转载当原作者发布；
- 未伪造 SHA、版本、LICENSE 或网络结果；
- 未放宽 1MB 安装策略、Gateway、SSRF 或域名白名单；
- 未修改或合并 `master`；
- 未把代理下载写成中国大陆直连成功；
- 未把静态审计 BLOCKED 的字节放入正式信任目录。

## 6. 交付报告

| 报告 | 内容 |
|---|---|
| `docs/k6-4-provider-implementation.zh-CN.md` | 本总报告 |
| `docs/k6-4-changqing-independent-provider.zh-CN.md` | 长青独立 Provider 实现、Mock 与真实 API 验证 |
| `docs/k6-4-playback-failover.zh-CN.md` | 播放候选、健康状态、故障切换与 11 类测试 |
| `docs/k6-4-community-integration-matrix.zh-CN.md` | 星澜 / 墨澜审计、13 项路线矩阵与阻塞证据 |

## 7. 测试与编译

### 7.1 实跑测试

| 模块 / 任务 | 套件数 | 用例 | 失败 | 错误 |
|---|---:|---:|---:|---:|
| `shared:desktopTest` | 90 | 452 | 0 | 0 |
| `persistence:settings:desktopTest` | 1 | 6 | 0 | 0 |
| `feature:providercatalog:desktopTest` | 1 | 5 | 0 | 0 |
| `androidApp:testDebugUnitTest` | 8 | 34 | 0 | 0 |
| `provider:sourceupdate:desktopTest` | 32 | 246 | 0 | 0 |
| `provider:sourceupdate:testAndroidHostTest` | 28 | 239 | 0 | 0 |
| `provider:lxruntime:desktopTest` | 14 | 136 | 0 | 0 |
| `provider:lxruntime:testAndroidHostTest` | 12 | 124 | 0 | 0 |
| `provider:changqing:desktopTest` | 2 | 6 | 0 | 0 |
| `provider:changqing:testAndroidHostTest` | 1 | 5 | 0 | 0 |
| `feature:playback:desktopTest` | 41 | 160 | 0 | 0 |
| `feature:playback:testAndroidHostTest` | 41 | 160 | 0 | 0 |
| **合计** | **271** | **1,573** | **0** | **0** |

`ChangqingIndependentProviderRealApiTest` 是 opt-in 真实验证，默认运行只覆盖“未配置环境变量时安全跳过”的分支；真实 API 证据单独用 `FUOE_REAL_VERIFY=1` 取得，见长青 Provider 专项报告。

### 7.2 编译

| 目标 | 结果 |
|---|---|
| `shared:compileAndroidMain` | 通过 |
| `androidApp:compileDebugKotlin` | 通过 |
| `shared:compileKotlinIosArm64` | 通过 |
| `shared:compileKotlinIosSimulatorArm64` | 通过 |
| `shared:compileTestKotlinIosArm64` | 通过 |
| `shared:compileTestKotlinIosSimulatorArm64` | 通过 |
| `provider:changqing:compileKotlinIosArm64` | 通过 |
| `provider:changqing:compileKotlinIosSimulatorArm64` | 通过 |
| `feature:playback:checkPlaybackFeatureBoundaries` | 通过 |

Windows 环境无 macOS，iOS 仅完成 klib / 编译产物验证，未做 framework link 与真机运行。

### 7.3 边界检查修复

第一次全量矩阵中，`feature:playback:checkPlaybackFeatureBoundaries` 因 Gradle 隐式依赖校验失败：任务把整个 `provider` 目录声明为输入，而同一构建中 provider 编译任务也写入该目录。失败是 Gradle 任务依赖校验，不是播放边界规则被破坏。

修复方式是把输入从目录级文件树改为具体文件集合：

```kotlin
// 声明为具体文件集合，避免把整个 provider 目录当输入而与 compile 任务产生隐式依赖。
inputs.files(providerKotlinSources.files)
```

修复后单独边界检查与完整矩阵均通过。边界规则本身未放宽。

## 8. 未解决项

1. Android 真机播放与持续播放未验证；
2. 中国大陆家庭宽带、移动网络、DNS / HTTPS / Range / 网络切换恢复未验收；
3. 星澜上游许可证冲突未澄清；
4. 墨澜字节存在静态实质阻断，且真实请求域名不可枚举；
5. 其余 10 项仍缺原作者发布链、SHA、脚本级许可或可独立实现的合法接口；
6. 健康状态尚未持久化，attempt 链尚未直接暴露给 UI。

## 9. K6.5 纠正说明

- 第 1 节表中“F 默认启用策略：保持关闭，13 候选与 changqing-independent 均不默认启用”已被 K6.5 推翻：
  - 13 项历史候选仍未准入、`defaultExecutableIds()` 仍为空；
  - `changqing-independent` 已从 Jamendo 整改为 Audius，并进入 `DEFAULT_ENABLED_PROVIDER_IDS`、`DEFAULT_PROVIDER_ORDER_IDS`、`PROVIDER_DEFAULTS_ADDED_IN_V2`；
  - 新增 `stellarwave-independent`、`yuanli-independent` 默认启用，`nianxin-preview` 注册但不默认启用；
- 第 4 节 `ChangqingOpenCatalogApi（Jamendo API v3.0）` 与 `ChangqingIndependentProviderFactory(dynamic.jamendoClientId)` 的注册描述已过时，现为 Audius API v1 且不接收 Jamendo 凭据；
- 详见 `docs/k6-5-target-integration-matrix.zh-CN.md`、`docs/k6-5-changqing-remediation.zh-CN.md`、`docs/k6-5-default-enable-migration.zh-CN.md`。

## 10. 提交记录

- 代码与主体文档提交：`c5e06b0190b5d39e6d8c6c1159661fa58ab08de6`
- SHA 回填提交：本提交（推送后远端 `work/android-community-discovery` HEAD 与本提交一致）
