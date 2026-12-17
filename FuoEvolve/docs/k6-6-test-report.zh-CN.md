# K6.6 全量测试与构建报告

## 1. 执行命令与结果

```bash
JAVA_HOME="D:/Soft/Java/jdk-17.0.5" ./gradlew \
  :shared:desktopTest \
  :persistence:settings:desktopTest \
  :feature:providercatalog:desktopTest \
  :androidApp:testDebugUnitTest \
  :provider:sourceupdate:allTests \
  :provider:lxruntime:allTests \
  :provider:changqing:allTests \
  :provider:community:allTests \
  :feature:playback:allTests \
  :shared:compileAndroidMain :androidApp:compileDebugKotlin \
  :shared:compileKotlinIosArm64 :shared:compileKotlinIosSimulatorArm64 \
  :shared:compileTestKotlinIosArm64 :shared:compileTestKotlinIosSimulatorArm64 \
  --no-daemon --continue --max-workers=2
```

结果：`BUILD SUCCESSFUL in 1m 15s`。测试合计 **1,759 用例，0 失败，0 错误，0 跳过**。

> 说明：首次以默认并发执行时出现一次 `LxTimerTest`（`provider:lxruntime`）的计时断言失败（期望 3/6 个 timer，实际 2/5），该用例与 K6.6 改动无关；单独以 `--rerun-tasks` 复跑 `:provider:lxruntime:desktopTest` 通过（`BUILD SUCCESSFUL`），随后以 `--max-workers=2` 复跑全量矩阵通过。此为高负载下的计时敏感用例波动，未修改其断言以掩盖问题。

## 2. 分任务用例统计

| 任务 | 用例数 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|
| `shared:desktopTest` | 500 | 0 | 0 | 0 |
| `persistence:settings:desktopTest` | 6 | 0 | 0 | 0 |
| `feature:providercatalog:desktopTest` | 5 | 0 | 0 | 0 |
| `androidApp:testDebugUnitTest` | 34 | 0 | 0 | 0 |
| `provider:sourceupdate:desktopTest` + `testAndroidHostTest` | 258 + 251 = 509 | 0 | 0 | 0 |
| `provider:lxruntime:desktopTest` + `testAndroidHostTest` | 136 + 124 = 260 | 0 | 0 | 0 |
| `provider:changqing:desktopTest` + `testAndroidHostTest` | 7 + 6 = 13 | 0 | 0 | 0 |
| `provider:community:desktopTest` + `testAndroidHostTest` | 59 + 53 = 112 | 0 | 0 | 0 |
| `feature:playback:desktopTest` + `testAndroidHostTest` | 160 + 160 = 320 | 0 | 0 | 0 |
| **合计** | **1,759** | **0** | **0** | **0** |

相比 K6.5（1,640）新增 119 个用例；其中 `shared` +26、`provider:sourceupdate` +14、`provider:community` +79。

opt-in 真实网络用例在未设置 `FUOE_REAL_VERIFY=1` 时按既有约定提前返回（计入执行数但不发网络请求）；开启后单独验证，见第 4 节。

## 3. 编译结果

- `:shared:compileAndroidMain`、`:androidApp:compileDebugKotlin` 通过；
- `:shared:compileKotlinIosArm64`、`:shared:compileKotlinIosSimulatorArm64` 通过（klib 编译，**未做 framework link**）；
- `:shared:compileTestKotlinIosArm64`、`:shared:compileTestKotlinIosSimulatorArm64` 通过；
- 现存警告均为存量问题（如 `PlaylistMigrationScreen.kt` 恒真条件、`DownloadQualitySelectionTest.kt` opt-in 提示），未因 K6.6 引入新编译错误。

## 4. 真实网络与验收脚本

### 4.1 生产 Kotlin 解析器 opt-in 测试

命令：`FUOE_REAL_VERIFY=1 ./gradlew :provider:community:desktopTest --tests '*K66CommunityProvidersRealApiTest*'` → `BUILD SUCCESSFUL`。

- FMA：搜索 id=114849（Auto Ran Star Tropic / Piano & Elektron），曲目页解析 CC0，Range 206 `audio/mpeg`，ffmpeg 2s；
- Scott Buckley：搜索 post 6057（In This Moment），重取得到新 MP3，Range 206 `audio/mpeg`，ffmpeg 2s；
- OpenGameArt：搜索 `jrpg2-piano`，作品页解析作者 Joth / CC0，Range 206 `audio/mpeg`，ffmpeg 2s。

全部使用 `Proxy.NO_PROXY` 直连；ffmpeg 解码不等于 App 播放器。

### 4.2 验收脚本

- `bash scripts/k6-6-acceptance.sh desktop`：报告 `build/k6-6-acceptance/20261217-124352-desktop.txt`，`PASS=28 FAIL=0 SKIP=0 PENDING=0`，覆盖 7 个来源的搜索/重取/Range 206/ffmpeg，全部 `curl --noproxy '*'` 且记录真实 remote_ip。
- `bash scripts/k6-6-acceptance.sh android`：报告 `build/k6-6-acceptance/20261217-125054-android.txt`，`PASS=0 FAIL=1`，无已授权设备，设备播放未执行（详见 `k6-6-android-playback-acceptance.zh-CN.md`）。

## 5. 本轮新增/更新的测试

- `provider/community`：`K66CommunityCatalogApiTest`、`ChangqingFmaProviderTest`、`NianxinFullProviderTest`、`QdyOpenGameArtProviderTest`、`CcLicenseMatrixTest`、desktop 侧 `K66CommunityProvidersRealApiTest`；
- `provider/sourceupdate`：`K66TargetProgressMatrixTest`；
- `shared`：`K66CommunityProviderRegistrationTest`、`K66CommunitySearchToPlaybackFlowTest`、`K66ProviderDefaultsRepositoryTest`；并更新 8 源/v2 语义的旧测试到 11 源/v3；
- 覆盖点包括：三个新来源的字段映射、空关键词不发请求、失败分类、URL 主机/slug 白名单、CC 许可全矩阵、JSON null 保守化、CC0 展示名、播放前重取与有限重试、未知下载许可门禁、试听与完整曲目身份隔离、单源失败不影响其它来源、v0/v1/v2→v3 分段迁移、显式关闭不回补、全关保持全关。

## 6. 提交信息（提交后回填）

- 代码/测试/脚本/文档提交：`6743900a5de329490e396341b7ab11d6b15c06ba`
- SHA 回填提交：本文件所在的回填提交（Hash 见分支 HEAD）
- 远端工作分支 HEAD：以推送后 `ls-remote origin refs/heads/work/android-community-discovery` 为准（SHA 回填提交）
- master 对照 SHA：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（未改动）
- 工作区状态：提交前仅含 K6.6 代码/测试/脚本/文档改动；提交后干净（构建产物在 `build/`，未入库）
