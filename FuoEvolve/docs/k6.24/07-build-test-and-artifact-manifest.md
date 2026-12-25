# K6.24-07 构建、测试与产物清单（K6.24-I）

## 一、执行的 Gradle 命令与退出码

均在 `FuoEvolve/` 下、JDK 17 (`D:/Soft/Java/jdk-17.0.5`)、`ANDROID_HOME=D:/Android/SDK` 执行；因本机 16GB 内存，测试与编译用 `-Dorg.gradle.jvmargs="-Xmx1600m -XX:MaxMetaspaceSize=512m -XX:+UseSerialGC"`、`-Dkotlin.compiler.execution.strategy=in-process`、`--no-daemon`、`--max-workers=1`（串行避免并发 flaky）；Release 打包用 `-Xmx1800m -XX:+UseG1GC`。

| 命令（缩写公共参数） | 退出码 | 结果 |
|---|---|---|
| `:provider:runtime:desktopTest :provider:stellarwave:desktopTest :feature:playback:desktopTest :shared:desktopTest :androidApp:testDebugUnitTest --continue`（定向） | 1 → 修复后 0 | 首次暴露 `@Volatile` 跨平台、206/降级/DNS 校验与 fixture 不匹配，逐项修复后通过 |
| `allTests :androidApp:testDebugUnitTest --continue` | 1 → 修复后 0 | 首次 `:provider:runtime:compileKotlinIosSimulatorArm64` / `:provider:stellarwave:compileKotlinIosSimulatorArm64` 因 `@Volatile` 失败；改 `kotlin.concurrent.Volatile` 后通过 |
| `allTests :androidApp:testDebugUnitTest ciArchitectureCheck ciAndroidTest --continue`（`--max-workers=1`） | **0** | 全绿；`BUILD SUCCESSFUL in 3m 32s` |
| `:androidApp:assembleDebug :androidApp:assembleRelease :androidApp:lintDebug --continue` | **0** | `BUILD SUCCESSFUL in 24m 49s`；Lint 0 error / 47 warning |
| `:androidApp:assembleRelease --rerun-tasks`（注入 `FUO_SIGNING_*` 测试 keystore） | **0** | 产出签名 Release APK，`BUILD SUCCESSFUL in 9m 38s` |

说明：`ciAndroidTest` 在无设备环境下的实际内容为 `gradle/ci-verification.gradle.kts` 定义的「全部 Android host 测试（`testAndroidHostTest`）+ `:androidApp:checkReleaseAarMetadata`、`:androidApp:compileDebugKotlin`、`:androidApp:compileDebugJavaWithJavac`、`:androidApp:processDebugResources`、`:androidApp:testDebugUnitTest`」，**不是真机连接测试**；`ciArchitectureCheck` 为各模块 `check*Boundaries` + `checkAppLoggerUsage`。

## 二、测试 XML 汇总

按计划书 9.1-4 汇总 `**/build/test-results/**/*.xml`（覆盖 `shared`、`feature`、`provider`、`playback`、`persistence`、`androidApp` 等全部子模块），取最终 `allTests` 串行全绿后的产物：

| 套件数 | 用例数 | failures | errors | skipped |
|---|---|---|---|---|
| 694 | 4101 | 0 | 0 | 0 |

- 期间观察到 1 次既有 `K67CommunitySearchToPlaybackFlowTest.singleProviderFailureDoesNotHideOtherK67ProviderResults` 并发 flaky（断言 `expected:<UpstreamContractChanged> but was:<Network>`；该测试 `searchTimeoutMillis=0L` 已禁用超时，属 `runTest` 虚拟时钟并发调度偶发）；单独 `--rerun-tasks` 与最终 `--max-workers=1` 串行全量均通过，与 K6.20 记载的同类既有并发 flaky 一致，非本阶段代码回归。
- 新增确定性测试均实际执行并通过：`AggregateUrlPolicySecurityTest`、`StreamPreflightProbeTest`、`AggregateCrossPlatformResolveTest`、`PlaybackErrorClassificationTest`、`UnifiedPlaybackRoutePlannerGateTest`、`SmartReplaceLatencyTest`、`ChineseSearchMergeTest`、`KotlinProviderSearchTimeoutTest`、`ProviderPresetMigrationTest`、`ProviderSessionStartupSearchTest`、`LocalPlaylistPlaybackEntryTest`、`PlaybackMediaSourcePolicyTest`、`AndroidPlaybackPlanCodecTest`、`StellarWaveProviderTest`、`AppSettingsRepositoryTest` 等。

## 三、构建产物与签名

| 产物 | 路径 | 大小 (bytes) | SHA-256 |
|---|---|---|---|
| Debug APK | `androidApp/build/outputs/apk/debug/androidApp-debug.apk` | 38,141,152 | `c71d1fb36d3872fa3444ae93a87077b2ded9d87aff8d00670afb2a2ea19323fc` |
| Release APK（测试 keystore 签名） | `androidApp/build/outputs/apk/release/androidApp-release.apk` | 10,571,682 | `988ecb9fb0472ef9bab6119d25941bf70c9b9c26f91b216eb6124d64a671c4bf` |

- `versionCode = 118`、`versionName = 01af58f`（`aapt dump badging` 实测，package `org.feeluown.mobile`）。
- **测试 keystore 签名，非正式上架签名**：`apksigner verify -v --print-certs` 输出 `Verifies`，`Verified using v2 scheme (APK Signature Scheme v2): true`，`Number of signers: 1`，证书 DN `CN=FuoEvolve K6.18 Test, OU=Local Test, O=FuoEvolve, L=Local, ST=Local, C=CN`，RSA 4096。仓库内不含 keystore 与口令，签名材料在仓库外 `~/.fuo-signing/`。
- Lint：`androidApp/build/reports/lint-results-debug.xml` → `errors=0`、`warnings=47`。

## 四、无设备导致的 `NOT_RUN` 项完整清单

`adb devices -l` 实测为空（真机 0，仅无设备 AVD 环境）。以下项在本机**未执行**，绝不伪造通过：

| 项 | 状态 | 原因 |
|---|---|---|
| `PLAYER_PLAYBACK_VERIFIED`（30 首在 App/Media3 播放器真实起播） | 0（NOT_RUN） | 无 Android 实体机 |
| `DEVICE_OUTPUT_VERIFIED`（实体机扬声器/耳机出声与听音） | 0（NOT_RUN） | 无实体机、无听音人员 |
| 同曲换线真机端到端（403/超时/HTML 触发 Media3 `onPlayerError` → `PlaybackFeatureOwner` 换线续播） | NOT_RUN | 无实体机；由 `PlaybackErrorClassificationTest` 等纯函数/协调器单测 + 脚本层故障注入分层覆盖 |
| Release 安装升级 / 后台持续播放 / 下载离线真机验收 | NOT_RUN | 无实体机 |
| 中国大陆家庭宽带 Wi-Fi / SIM 移动数据直连一致性 | NOT_RUN | 本机经代理 `127.0.0.1:7897` 出网，出口 `1.162.173.23`，非大陆纯直连 |
| 真实电视/音响 DLNA 投屏与电视歌词持续发布 | NOT_RUN / DEFERRED | 无电视实体设备；电视歌词生产宿主持续发布/二维码入口本阶段 `DEFERRED`（P3），K6.23 歌词白名单与 token 安全测试保持全绿 |
