# K5-R1：最新代码基线构建与 Android 真机验收

> 本阶段是发布前验证，不是新功能开发。核心目标：中国大陆普通家庭用户安装 App 后无需导入音源脚本/配置服务器/手动配置网络，即可直接搜索和播放；只有具备充分下载授权的曲目才允许下载。
> **分工说明（用户明确）**：本轮 AI 只负责"最新代码基线构建 + 产物核验"，Android 真机测试由用户本人执行。因此所有真机/网络/听音项均标记 `NOT_RUN`（等待用户实测），AI 不伪造任何真机结果、不用编译成功替代真机验收。
> 执行时间：2026-11-21 14:35–14:38 GMT+8。

---

## 1. 最终判定

| 项目 | 结果 | 依据 |
|---|---|---|
| `ANDROID_BUILD` | **PASS** | 基于最新远端 HEAD 干净构建 APK，产物核验完成（§2–§4） |
| `ANDROID_INSTALL` | NOT_RUN | 由用户真机自测 |
| `ANDROID_SEARCH` | NOT_RUN | 由用户真机自测 |
| `ANDROID_PLAYBACK` | NOT_RUN | 由用户真机自测 |
| `CN_NETWORK_WIFI` | NOT_RUN | 无家庭宽带真机环境，用户自测 |
| `CN_NETWORK_MOBILE` | NOT_RUN | 无大陆 SIM 真机环境，用户自测 |
| `DOWNLOAD_GUARD` | NOT_RUN（真机侧） | 代码侧双层门禁已在 K5-D 验证；真机行为由用户自测 |
| `RELEASE_SIGNING` | **BLOCKED** | 正式签名四变量全 UNSET、无 keystore；未生成自签名冒充 |
| `RELEASE_CANDIDATE` | **NOT_RUN** | 真机关键验收未执行，不具备候选判定条件 |

本阶段完成标准中"拿到最新代码构建的 APK"已达成；"在真实手机完成核心搜索与播放验收"由用户后续执行，本报告不代填结果。

---

## 2. 基线确认（执行前现查，完整 SHA）

| 项 | 值 | 结论 |
|---|---|---|
| 远端 work（fetch 后 ls-remote） | `79df16112d8d82dc715cf0da41f167d6250234f0` | 一致 |
| 本地 HEAD | `79df16112d8d82dc715cf0da41f167d6250234f0` | 与远端一致 |
| 远端 master | `fc05530c09966dedacb413168a1dc6fda0d3afe1` | 未修改、未合并、未推送 |
| 工作区 | `git status --porcelain` = 0 行 | 干净 |
| K5-D 四提交 | `fdffda2`/`21dd500`/`ef50da0`/`79df161` 全部 `merge-base --is-ancestor HEAD` = true | 全部在历史 |
| 构建来源 | 本次确认的最新 HEAD，未复用历史 APK | PASS |

远端 HEAD 与 K5-D 提交关系符合任务书 §2.6，未切换旧提交。

---

## 3. 签名环境与构建类型

| 项 | 实测 |
|---|---|
| `FUO_SIGNING_STORE_FILE` / `STORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` | 全 UNSET |
| 项目内 `*.jks`/`*.keystore`、`local.properties` | 无 |
| `RELEASE_SIGNING` | **BLOCKED**（不生成/替换/提交私钥，不用 Debug 冒充正式签名） |
| 本轮构建类型 | **Debug APK**，仅用于真机功能测试，**不是正式发布候选包** |

---

## 4. 构建产物核验

| 字段 | 值 |
|---|---|
| 完整 Git SHA | `79df16112d8d82dc715cf0da41f167d6250234f0` |
| 构建命令 | `./gradlew :androidApp:clean :androidApp:assembleDebug --no-daemon -Porg.gradle.java.installations.paths=/e/mypro/.tools/jdk-25.0.5+8` |
| 构建环境 | JDK 25.0.5 Temurin / Gradle 9.5.0 / AGP 9.1.1 / ANDROID_HOME=D:\Android\SDK（platform 37） |
| 构建耗时/结果 | 3m8s，BUILD SUCCESSFUL（370 tasks: 64 executed/12 cache/294 up-to-date） |
| 产物路径（构建） | `androidApp/build/outputs/apk/debug/androidApp-debug.apk` |
| 交付路径 | `E:/mypro/FuoEvolve-local-test/FuoEvolve-79df161-debug-20261121.apk` |
| 文件大小 | 36,861,773 字节（35.15 MiB） |
| 完整文件 SHA256 | `86f0ca80c550beddaeb7ea082fd0b615b65aa6bec48bfe5269b9e777608e3743` |
| SHA256 校验方式 | 流式逐 1MB 读取 36,861,773 字节（与文件大小一致）；源与交付副本 sha256sum 一致 |
| applicationId | `org.feeluown.mobile` |
| versionCode / versionName | **45 / `79df161`** —— versionName 为本次 HEAD 短 SHA，**无 dirty 标记**，证明来自干净最新代码 |
| minSdk / targetSdk / compileSdk | 24 / 35 / 37 |
| ABI | `arm64-v8a`、`x86_64` |
| 结构 | ZIP 有效（testzip=None），519 条目，22 个 dex |
| 签名 | v2，`CN=Android Debug`，证书 SHA256 `971df9ab8144be255c1bd9c48b7bae340b227dfe7ef0e7d70973c0f33b5e325f`（**Debug 签名，非 Release**） |
| dirty build | 否（versionName 无 `-dirty`） |

---

## 5. 真机验收清单（用户自测，AI 不代填）

以下各项由用户在本 APK 上实测，报告预留记录位。AI 未执行、未观察、不推断结果，全部 `NOT_RUN` 直到用户填写。

### 5.1 安装与首次启动（NOT_RUN）
- [ ] 安装成功、包名/版本正确（`org.feeluown.mobile` / versionCode 45 / versionName 79df161）
- [ ] 首次启动无崩溃、无需导入脚本/音源/服务器配置
- [ ] 默认音源状态符合设计；搜索/播放/设置页正常显示
- [ ] 退出重启后基本状态正常

### 5.2 搜索（NOT_RUN）
- [ ] 中文歌名 / 中文歌手名 / 英文歌名 / 不存在关键词
- [ ] 记录实际 Provider、是否返回、有无重复/明显错误、空结果/超时/网络错误提示、取消后是否忽略过期结果
- 禁止用模拟/缓存数据冒充实时搜索

### 5.3 播放（NOT_RUN）
- [ ] 点击播放确实开始、进度持续推进、暂停/继续/切歌/停止正确
- [ ] 锁屏/后台行为、网络中断与恢复重试
- [ ] 连续播放至少 3 首不同曲目
- 必须区分：搜索成功 / URL 解析成功 / HTTP 响应成功 / 真实解码持续播放 / **人工实际听到声音**。不得只凭状态或进度条声称听音通过。

### 5.4 下载许可行为（NOT_RUN，真机侧）
- [ ] 未知许可显示"待核实"；禁止曲目显示拒绝原因
- [ ] 无授权不发下载请求；不因"个人使用"自动放行
- [ ] 恢复任务重核验；过期/缺失/无法确认许可按安全策略处理
- [ ] 直接调 Repository 无法绕过门禁（代码侧已由 K5-D 单元测试验证）
- 若未找到明确授权曲目，记录 `DOWNLOAD_ALLOWED_TRACKS=0`，不得强行放行

### 5.5 中国大陆网络（NOT_RUN）
- [ ] 家庭宽带 Wi-Fi、大陆 SIM 移动数据、两者切换
- [ ] DNS/TLS/超时/HTTP 状态码可观察错误；是否使用代理/VPN/中转
- 代理环境不得冒充大陆直连；无真实家庭宽带/SIM 则对应项 NOT_RUN

---

## 6. 未解决问题及影响

1. `RELEASE_SIGNING=BLOCKED`：本 APK 为 Debug 签名，可作功能验收但**不可作为正式发布版本**。
2. 真机/网络/听音全部 NOT_RUN：产品"开箱即用"结论仍需用户实测证据，编译成功不能替代。
3. K5-D 报告中的下载链路遗留（下载复用播放 resolve、未统一经 ProviderNetworkGateway、iOS 无许可快照）不影响本 APK 的"默认拒绝未知许可"安全目标，但未做真机下载验证。
4. 本机网络为公司内网（192.168.6.x），无家庭宽带/WLAN、无真机无 SIM，不具备 AI 侧真机验收条件。

---

## 7. 是否建议进入发布候选阶段

**暂不建议。** 关键真机验收（安装/搜索/播放/网络/下载门禁）尚未执行，正式签名为 BLOCKED。建议流程：
1. 用户用本 APK 完成 §5 真机自测并记录结果；
2. 若发现阻断缺陷，保存日志/复现/设备信息，单独提最小修复并重建新 SHA 的 APK；
3. 真机关键项通过 + 正式签名材料齐备后，再评估进入发布候选阶段。

---

## 8. 本阶段改动与证据索引

- 本阶段 AI 侧**无业务代码改动**，未推送新提交；仅构建产物 + 新增本报告文档。
- 证据：远端/本地 SHA、K5-D 提交链、构建命令与 BUILD SUCCESSFUL、APK SHA256/versionName/签名均记录在 §2–§4。
- 工作区干净、master 未动、未生成密钥、未伪造 PASS。
