# K6.18 真机测试环境与设备矩阵

## 1. 阶段性质与基线

K6.18《Android 真机、中国大陆网络与真实播放验收》的唯一评价标准是：普通中国用户安装 FuoEvolve 后，能否在自己的 Android 手机和中国大陆网络环境中找到想听的中文歌曲，并持续、稳定地听到完整歌曲。

- 工作分支：`work/android-community-discovery`
- 基线 HEAD：`8959b67b135a8f79d6b8959bdafebe1e6c5f0f15`
- master 基线：`fc05530c09966dedacb413168a1dc6fda0d3afe1`（`git ls-remote` 复核未变动；本阶段不合并、不推送 master）
- 本阶段未修改任何产品代码、测试代码或构建脚本，仅新增报告与验收证据

**结论先行：本机未连接任何真实 Android 手机，也不具备中国大陆手机网络环境；任务 A（真机测试环境准备）中的真机矩阵与测试网络均未完成，标记 BLOCKED。已完成仓库外测试签名准备、签名 Release 包构建与 API 37 模拟器补充冒烟，但模拟器冒烟不计入真机验收。**

## 2. 真机设备矩阵（A1）

执行 `adb devices -l` 输出为空，连接的真机数量为 0。

| 序号 | 要求 | 厂商 | 机型 | Android 版本 | API | ABI | 存储 | 省电策略 | 状态 | 原因 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | Android 13+ 真机 | — | — | — | — | — | — | — | **BLOCKED** | 无真机连接 |
| 2 | Android 10–12 真机或不同厂商设备 | — | — | — | — | — | — | — | **BLOCKED** | 无真机连接 |

- 真机数量：0（要求 ≥2 台，且至少覆盖 Android 13+ 与 Android 10–12 或不同厂商）；
- 厂商/机型/Android 版本/API/ABI/存储/省电策略：全部无真机数据，不填猜测值；
- 模拟器 `Medium_Phone`（Android 17 / API 37 / x86_64 / 2GB RAM）仅用于补充冒烟，见第 5 节，**不作为真机矩阵成员**。

证据：`docs/evidence/k6-18/device-probe.txt`。

## 3. 测试网络矩阵（A3）

| 序号 | 网络类型 | 要求 | 状态 | 原因 |
| --- | --- | --- | --- | --- |
| 1 | 中国大陆家庭 Wi-Fi | 手机连接真实家庭宽带 Wi-Fi，关闭 VPN/代理 | **BLOCKED** | 无真机、无受控家庭 Wi-Fi 环境 |
| 2 | 中国大陆移动数据 | 4G/5G 蜂窝网络，关闭 VPN/代理 | **BLOCKED** | 无真机、无中国大陆 SIM/移动数据环境 |
| 3 | Wi-Fi ↔ 移动数据切换 | 播放中切换并观察恢复 | **BLOCKED** | 无真机与受控网络 |
| 4 | 弱网/不同运营商 | 限速、丢包、不同运营商 | **BLOCKED** | 无真机与受控网络 |

本机主机层探测仅作环境记录，明确**不是** K6.18 网络验收结果：

- 本机存在系统/工具代理环境变量（指向本机回环代理端口），另有 `127.0.0.1:7897` 代理端口监听；
- 本机 Windows 主机直连探测（`--noproxy '*'`）：`https://www.baidu.com` → 200 / 1.50s；`https://music.163.com` → 200 / 0.33s；
- 上述结果既不是 Android 手机结果，也不是中国大陆家庭 Wi-Fi/移动数据结果，更不是应用内真实播放结果；不得用代理成功冒充大陆直连。

证据：`docs/evidence/k6-18/network-environment.txt`。

## 4. 测试签名与构建准备（A2，已完成部分）

- 在仓库外生成本地测试 keystore：`~/.fuo-signing/k6-18-test.jks`（PKCS12、RSA 4096、10 年、别名 `fuo-k618-test`）；
- 密码保存在同目录本地属性文件，**未提交仓库、未写入日志、未写入报告**；
- 使用该测试 keystore 构建签名 Release APK：`androidApp/build/outputs/apk/release/androidApp-release.apk`
  - 大小：10,440,610 bytes
  - SHA-256：`43b8990435bc1c891c4c4a334564a7c658bfcf2dc2064f759dcc01a8eb9cac3b`
  - versionCode 100 / versionName `8959b67`；minSdk 24 / targetSdk 35 / compileSdk 37
  - `apksigner verify` = **Verifies**（APK Signature Scheme v2）
  - 证书 DN：`CN=FuoEvolve K6.18 Test, OU=Local Test, O=FuoEvolve, L=Local, ST=Local, C=CN`
  - 证书 SHA-256：`e31e2f1c3412bba422b02aa3a89defac60904a68e141ee60d2579e13d26b1f9a`
  - `debuggable=false`；ABI：arm64-v8a、x86_64；R8 关键类保留
- 该签名仅用于 K6.18 真机/升级验收测试，**不是正式发布签名**，不得对外分发。

证据：`docs/evidence/k6-18/release-signed-build.log`、`signed-apk-info.txt`。

## 5. 模拟器补充冒烟（不计入真机验收）

| 项目 | 结果 |
| --- | --- |
| 设备 | Android Emulator `Medium_Phone`，Android 17 / API 37，x86_64，2GB RAM |
| 安装 | `adb install -r androidApp-release.apk` → Success |
| 包信息 | `org.feeluown.mobile` versionCode=100 versionName=8959b67 minSdk=24 targetSdk=35 primaryCpuAbi=x86_64 |
| 冷启动 | `am start -W` → Status ok，LaunchState COLD，TotalTime 5097ms |
| 崩溃 | 启动后进程存在（pid 3357）；`logcat -b crash` 无记录；无 FATAL EXCEPTION |
| 首屏 | 焦点 `org.feeluown.mobile/.MainActivity`；首屏文本「选择音乐来源 / 选择希望 FuoEvolve 使用的音乐服务，之后仍可在音源管理中修改。」 |
| 产物 | `emulator-launch.png`、`emulator-launch-ui.xml` |

边界：模拟器没有真实扬声器/耳机听音，不是真实厂商系统，也没有中国大陆家庭 Wi-Fi/移动数据；以上只证明测试签名 Release 包可安装、可冷启动、首屏可渲染且未崩溃，**不能替代任何真机验收项**。

证据：`docs/evidence/k6-18/emulator-smoke.txt`、`emulator-boot.log`、`emulator-launch.png`、`emulator-launch-ui.xml`。

## 6. 测试素材与测试集准备情况

| 素材 | 要求 | 实际 | 状态 |
| --- | --- | --- | --- |
| 合法本地测试音频 | ≥30 首，覆盖 MP3/AAC/M4A/FLAC/WAV、中文文件名/艺术家/专辑、同名不同文件 | 0 首 | **BLOCKED** |
| 中文搜索查询集 | ≥50 条 | 0 条 | **BLOCKED** |
| 合法可播放曲目清单 | ≥20 条 | 0 条 | **BLOCKED** |
| 明确允许下载的合法曲目 | 用于完整落盘与离线播放 | 0 条 | **BLOCKED** |
| K6.17 同签名升级基线包 | 用于覆盖升级保留数据 | 无（K6.17 为 unsigned 包，且本轮测试 keystore 为新生成） | **BLOCKED** |

## 7. 阻塞与解除条件

阻塞详见 `docs/evidence/k6-18/blockers.md`。解除阻塞至少需要：

1. 连接至少两台真实 Android 手机（Android 13+ 与 Android 10–12 或不同厂商），开启 USB 调试并授权；
2. 提供中国大陆家庭 Wi-Fi 与手机移动数据网络环境，测试时关闭 VPN/代理；
3. 提供 30 首合法本地测试音频与 50 条中文查询测试集；
4. 提供明确允许下载的合法测试曲目；
5. 提供与测试签名一致的 K6.17 基线包（或允许用同一测试 keystore 重签 K6.17 基线包）。

## 8. 结论

| 任务 | 状态 | 说明 |
| --- | --- | --- |
| A1 真机设备矩阵 | **BLOCKED** | 真机数量 0；无厂商/机型/Android/API/ABI/存储/省电策略数据 |
| A2 测试签名与 Release 包 | **PASS（仅测试准备）** | 仓库外测试 keystore；签名 Release APK `apksigner verify` 通过 |
| A3 测试网络矩阵 | **BLOCKED** | 无中国大陆家庭 Wi-Fi/移动数据/切换/弱网环境 |
| 模拟器补充冒烟 | **PASS（补充，不计入验收）** | 安装/冷启动/首屏/无崩溃 |
