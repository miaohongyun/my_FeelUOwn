# K6.17 正式签名准备与版本管理

## 1. 签名配置

`androidApp/build.gradle.kts` 通过 4 个环境变量（或 `local.properties` 同名属性）读取正式签名：

| 变量 | 用途 |
| --- | --- |
| `FUO_SIGNING_STORE_FILE` | keystore 路径（相对仓库根目录或绝对路径） |
| `FUO_SIGNING_STORE_PASSWORD` | keystore 密码 |
| `FUO_SIGNING_KEY_ALIAS` | 签名 key alias |
| `FUO_SIGNING_KEY_PASSWORD` | key 密码 |

行为：

- `hasFuoSigningConfig` 要求四者**全部非空**；
- 齐全时 Debug 与 Release 均使用 `signingConfigs.getByName("fuo")`；
- **Release 缺签名时不设置 `signingConfig`**，产出 `androidApp-release-unsigned.apk`，绝不回退 Debug 签名；
- 仓库 `.gitignore` 已包含 `local.properties`、`signing/`、`*.jks`、`*.keystore`；仓库内未发现任何 keystore 文件；
- 报告与证据不包含任何密码、密钥或 `local.properties` 内容。

### 当前状态

本次验证环境 4 个 `FUO_SIGNING_*` 均未设置（`UNSET`），仓库无 keystore，因此：

- Release APK 构建成功但为 **unsigned**；
- `apksigner verify --verbose --print-certs` 输出 `DOES NOT VERIFY / ERROR: Missing META-INF/MANIFEST.MF`，确认未被 Debug 密钥签名；
- **正式签名状态：BLOCKED**，需发布负责人在安全环境提供 keystore 与密码后重新执行 `:androidApp:assembleRelease` 并验证签名。

正式签名命令示例（变量由 CI secret 或本机环境注入，不写入仓库）：

```bash
FUO_SIGNING_STORE_FILE=/secure/path/fuo-release.jks \
FUO_SIGNING_STORE_PASSWORD=*** \
FUO_SIGNING_KEY_ALIAS=*** \
FUO_SIGNING_KEY_PASSWORD=*** \
./gradlew :androidApp:assembleRelease
```

## 2. 版本号策略

### 2.1 versionName

优先级：

1. `FUO_VERSION_NAME` 显式覆盖（非空）；
2. CI tag 构建（`GITHUB_REF_TYPE=tag`）：`GITHUB_REF_NAME` 必须匹配 `\d+(?:\.\d+){2,3}`（3 或 4 段数字版本），否则构建直接失败；
3. `git describe --tags --match "[0-9]*" --always`（**已移除 `--dirty`**）；
4. 回退 `0.1.0`。

移除 `--dirty` 的原因：同一提交在工作区有未提交改动时会生成 `364543f-dirty` 等不可复现版本名。本次修复前 Debug 合并清单为 `versionName="364543f-dirty"`，修复后为 `versionName="364543f"`。

### 2.2 versionCode

优先级：

1. `FUO_VERSION_CODE` 显式覆盖（必须可解析为正整数）；
2. 取 `merge-base HEAD master/origin/master` 的提交计数（`git rev-list --count`）；
3. 无 `master`/`origin/master` 引用时回退 `HEAD` 的提交计数；
4. 最终回退 `1`。

设计意图：

- 以 master 基线提交计数，使工作分支提交不会推高/污染发布 versionCode；
- 提交计数沿历史单调递增，正常发布不会倒退；
- 显式 `FUO_VERSION_CODE` 用于发布渠道强制保证单调递增（例如修复本地缺少 master 引用时的计数差异）；
- 本次本地环境无 `master`/`origin/master` ref，实际取 `HEAD` 计数 `98`，与 Debug/Release 合并清单一致。

### 2.3 本次构建版本信息

- `versionCode = 98`
- `versionName = 364543f`（基线提交 `364543f74948a3b47054da70d0f0cce60681db21` 的短 SHA）
- 验证证据：`docs/evidence/k6-17/version-signing-check.txt`、Debug/Release 合并清单、`aapt dump badging`

## 3. 自动化测试

`ReleaseConfigurationAuditTest`（9 项）中与版本/签名相关的 4 项：

- `versionNameDoesNotDependOnUncommittedWorkingTree`：构建脚本可执行行不得出现 `--dirty`，必须支持 `FUO_VERSION_NAME` 与 CI tag 校验；
- `versionCodeSupportsExplicitOverrideAndNeverFallsBackToZero`：必须支持 `FUO_VERSION_CODE`、基于 `rev-list`、正数回退；
- `releaseNeverFallsBackToDebugSigningWhenFuoSigningIsMissing`：Release 块不得出现 `signingConfigs.getByName("debug")`，必须由 `hasFuoSigningConfig` 守护；
- `releaseBuildEnablesMinificationAndResourceShrinking`：Release 必须开启 R8 与资源压缩。

`ReleaseConfigurationAuditTest` 随 `:androidApp:testDebugUnitTest` 执行通过（18 个测试类 117 个 testcase，0 失败）。

## 4. 结论

- 版本号可复现、不依赖本地未提交状态，支持显式覆盖与 CI tag 校验；
- 正式签名配置就绪但缺少发布密钥 → **BLOCKED**；
- 未提交任何 keystore/密码；未修改 master。
