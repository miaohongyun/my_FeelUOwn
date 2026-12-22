# K6.18 缺陷与阻塞问题记录

## 1. 说明

本阶段的目标是真实真机、中国大陆网络与真实听音验收。由于执行环境不具备真机、手机网络与测试素材，本轮产生的问题以**环境阻塞项（BLOCKER）**与**继承自 K6.17 的已知问题（KI）**为主；产品代码与测试代码本阶段未修改，自动化回归全部通过，**未发现新的 P0/P1/P2 代码缺陷**。但必须强调：真机用例未执行，不能据此宣称真机运行无缺陷。

## 2. 环境阻塞项（BLOCKER）

### BLOCKER-01：无真实 Android 手机

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（环境） |
| 影响任务 | A1、B、C、D、E、F、G（真机部分）、H、I（真机缺陷回归） |
| 复现步骤 | 执行 `adb devices -l`，输出为空；`adb devices` 无任何设备 |
| 设备 | 无（真机数量 0） |
| 网络 | 不适用 |
| 日志/证据 | `docs/evidence/k6-18/device-probe.txt`、`blockers.md` |
| 根因 | 执行环境未连接物理 Android 设备；仅有 AVD 模拟器 `Medium_Phone`（API 37 x86_64） |
| 修复提交 | 无（非代码缺陷，需环境提供真机） |
| 回归 | 模拟器补充冒烟通过（安装/冷启动/首屏/无崩溃），不计入真机验收 |

### BLOCKER-02：无中国大陆手机网络环境

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（环境） |
| 影响任务 | A3、D3、E2-03/E2-04、G（真机网络） |
| 复现步骤 | 本机为 Windows 主机，存在代理环境变量与 `127.0.0.1:7897` 代理监听；无手机 Wi-Fi/移动数据环境 |
| 设备 | 无真机 |
| 网络 | 无中国大陆家庭 Wi-Fi、无中国大陆 4G/5G 移动数据、无 Wi-Fi↔移动数据切换与弱网条件 |
| 日志/证据 | `docs/evidence/k6-18/network-environment.txt` |
| 根因 | 环境限制；主机层直连探测（baidu 200/1.50s、music.163 200/0.33s）不能替代手机与大陆网络验收 |
| 修复提交 | 无（非代码缺陷） |
| 回归 | 未执行（NOT_RUN） |

### BLOCKER-03：无合法测试素材与测试集

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（环境） |
| 影响任务 | C（≥30 首本地音频）、D1（≥50 条中文查询）、D2/E（≥20 条合法可播放曲目） |
| 复现步骤 | 仓库与设备未准备任何测试音频、查询集、曲目清单（均为 0） |
| 设备 | 无真机 |
| 网络 | 不适用 |
| 日志/证据 | `docs/evidence/k6-18/not-run-cases.csv`、`blockers.md` |
| 根因 | 未提供合法测试素材与测试集；不得使用系统提示音、合成音或未授权音频充数 |
| 修复提交 | 无（非代码缺陷） |
| 回归 | 未执行（NOT_RUN） |

### BLOCKER-04：无与测试签名一致的 K6.17 覆盖升级基线包

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（环境） |
| 影响任务 | B2 覆盖升级（保留数据）、升级异常 |
| 复现步骤 | K6.17 交付包为 unsigned APK；K6.18 测试 keystore 为本轮新生成，无同签名旧版本包可覆盖安装 |
| 设备 | 无真机 |
| 网络 | 不适用 |
| 日志/证据 | `docs/evidence/k6-18/signed-apk-info.txt`、`blockers.md` |
| 根因 | 缺少同签名 K6.17 基线包（需用同一测试 keystore 重签或提供正式签名基线） |
| 修复提交 | 无（非代码缺陷） |
| 回归 | 未执行（NOT_RUN）；`DataUpgradeSafetyTest` 3 项 JVM 测试通过，仅逻辑层 |

### BLOCKER-05：无明确允许下载的合法曲目

| 字段 | 内容 |
| --- | --- |
| 严重级别 | 阻塞（环境） |
| 影响任务 | F 下载完整落盘与离线播放 |
| 复现步骤 | 未提供明确允许下载的合法测试曲目与校验值 |
| 设备 | 无真机 |
| 网络 | 无中国大陆网络 |
| 日志/证据 | `docs/k6-18-download-offline.zh-CN.md`、`blockers.md` |
| 根因 | 缺少可合法下载的测试曲目；不得为了验收放宽 `evaluateDownloadPermission()` 的 UNKNOWN 默认拒绝 |
| 修复提交 | 无（非代码缺陷；下载许可门禁未修改） |
| 回归 | 许可门禁自动化测试通过（`TrackLicenseTest` 等） |

## 3. 继承自 K6.17 的已知问题（KI）

| 编号 | 问题 | 影响 | 当前状态 | 证据/说明 |
| --- | --- | --- | --- | --- |
| KI-01 | 正式发布签名缺失 | 无法发布可升级的正式签名包 | **BLOCKED** | 环境无正式 `FUO_SIGNING_*` 与发布 keystore；K6.18 仅生成仓库外测试 keystore（非正式发布签名），按设计缺签名不回退 Debug 签名 |
| KI-02 | 全局 `cleartextTrafficPermitted="true"` | 允许任意明文 HTTP | **已知问题（未修改）** | 为局域网自建曲库/投屏保留；未关闭 TLS 校验、未信任用户 CA、未新增放宽域名；收窄建议见 `k6-18-network-security.zh-CN.md` 第 3 节；Lint 有 1 条 `InsecureBaseConfiguration` warning |
| KI-03 | 现代中文流行曲库真实可播放为 0；墨澜 `NOT_IMPLEMENTED` | 用户难以找到想听的中文歌曲 | **NO-GO** | 缺少合法开放授权的主流商业曲库来源与墨澜 API Key；本阶段不新增 Provider、不充数 |
| KI-04 | Android Lint 42 条 warning | 非阻断 | 已知 | 0 error / 42 warning；主要为 `UseKtx` 27、`ApplySharedPref` 6、`InlinedApi` 2、`PrivateApi` 2 等；报告见 `docs/evidence/k6-18/android-lint-report.txt` |
| KI-05 | K6.17 基线包为 unsigned | 无法直接用于覆盖升级测试 | 已知 | 需同签名基线包，见 BLOCKER-04 |

## 4. 本轮工具链观察（非产品缺陷）

- 生成仓库外测试 keystore 的本地 Python 脚本在读取 `keytool` 非 UTF-8 输出时出现一次 `UnicodeDecodeError`，但 `keytool` 已成功生成 keystore 且属性文件已写入；已复核 keystore 可用（签名 Release 构建与 `apksigner verify` 通过），不影响任何交付物；
- Git Bash 下 `adb shell uiautomator dump /sdcard/window.xml` 的路径会被 MSYS 自动转换，已通过 `MSYS_NO_PATHCONV=1` 规避；仅影响本机命令调用，不涉及产品代码。

## 5. 缺陷统计

| 类别 | 数量 | 说明 |
| --- | --- | --- |
| 新发现 P0 代码缺陷 | 0 | 未修改代码；自动化回归通过 |
| 新发现 P1 代码缺陷 | 0 | 同上 |
| 新发现 P2 代码缺陷 | 0 | 同上 |
| 环境阻塞 BLOCKER | 5 | BLOCKER-01 ~ 05 |
| 继承已知问题 KI | 5 | KI-01 ~ 05 |
| 真机未执行用例 | 见 `not-run-cases.csv` | 60+ 项标记 BLOCKED/NOT_RUN |

**重要边界：本轮没有执行真机用例，因此「未发现新缺陷」只代表自动化与静态层面，不代表真机运行无缺陷。**
