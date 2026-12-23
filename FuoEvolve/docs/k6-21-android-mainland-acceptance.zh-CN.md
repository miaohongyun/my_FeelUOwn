# K6.21-D 中国大陆 Android 真机与网络验收

- 日期：2026-12-23
- 分支：`work/android-community-discovery`；基线 HEAD `05a57546e47a360dd1d4d638e20fd6d45f922106`（K6.20）。
- 性质：**只做真实资源探测、审计与报告，未修改任何生产代码，未修改历史报告，未 commit/push。**
- 配套结构化证据：`docs/evidence/k6-21/android-device-info.json`、`docs/evidence/k6-21/mainland-network-probe.json`。
- 总判定：**RESOURCE_BLOCKED / NOT_RUN**。无 Android 实体手机，无中国大陆家庭 Wi-Fi 或移动数据直连，本机经本地代理出网；**不宣布真机通过、不宣布大陆网络通过**。

## D1 测试资源真实命令核查

### D1.1 Android 实体手机（命令与真实输出）

```bash
$ MSYS_NO_PATHCONV=1 "D:/Android/SDK/platform-tools/adb.exe" devices -l
List of devices attached
$ echo "EXIT=$?"
EXIT=0
```

stderr：`* daemon not running; starting now at tcp:5037` / `* daemon started successfully`。

**结论**：`adb` daemon 启动成功，但设备列表为空（`attachedDeviceCount = 0`）。**无任何 Android 实体手机或模拟器**。

### D1.2 网络环境与代理（命令与脱敏真实输出）

已执行 `ipconfig`、`netstat -ano | grep -E "7897|7890|1080|LISTENING"`、`env | grep -i proxy`、`Get-NetAdapter`、`Get-DnsClientServerAddress -AddressFamily IPv4`。

```text
=== ipconfig（客户端 IP 已脱敏为 [REDACTED_CLIENT_IP]）===
以太网适配器 以太网:
   连接特定的 DNS 后缀 . . . . . . . : dev.internal
   IPv4 地址 . . . . . . . . . . . . : [REDACTED_CLIENT_IP]
   子网掩码  . . . . . . . . . . . . : 255.255.255.192
   默认网关. . . . . . . . . . . . . : [REDACTED_CLIENT_IP]

以太网适配器 vEthernet (Default Switch):
   IPv4 地址 . . . . . . . . . . . . : [REDACTED_CLIENT_IP]
   默认网关. . . . . . . . . . . . . :

=== Get-NetAdapter ===
Name                       InterfaceDescription               Status LinkSpeed
vEthernet (Default Switch) Hyper-V Virtual Ethernet Adapter   Up     10 Gbps
以太网                     Realtek PCIe GbE Family Controller Up     1 Gbps

=== Get-DnsClientServerAddress -AddressFamily IPv4 ===
以太网: {[REDACTED_CLIENT_IP]}
（Loopback Pseudo-Interface 1 / vEthernet 无 IPv4 DNS）

=== netstat -ano（代理监听摘录）===
  TCP    127.0.0.1:7897    0.0.0.0:0    LISTENING    6324
  TCP    127.0.0.1:7897    127.0.0.1:... ESTABLISHED  6324   （多条活动连接）

=== env | grep -i proxy（仅代理项，省略其余环境变量中的凭据）===
HTTP_PROXY=http://127.0.0.1:57349
HTTPS_PROXY=http://127.0.0.1:57349
http_proxy=http://127.0.0.1:57349
https_proxy=http://127.0.0.1:57349
NO_PROXY=127.0.0.1,localhost,::1
```

脱敏说明：客户端 IPv4/IPv6 地址、代理凭据、Cookie、Token 与播放 URL query/vkey 均未写入证据；`127.0.0.1` 为本地回环代理监听地址，保留用于说明出网路径。读取 Windows 注册表的 `reg.exe` 被沙箱安全策略拦截（`PROGRAM BLOCKED BY SECURITY POLICY`），未重试或以等价方式绕过；代理事实已由 `netstat` 与环境变量独立取证。

**结论**：

- 本机仅有一块**有线企业以太网**（DNS 后缀 `dev.internal`）与一块 Hyper-V 虚拟交换机；**无 Wi-Fi 适配器、无 SIM/移动数据接口**。
- **存在本地代理**：`127.0.0.1:7897` 监听且多条 ESTABLISHED，以及 `HTTP_PROXY/HTTPS_PROXY=http://127.0.0.1:57349`。
- 本机属于**公司/开发内网经本地代理出网**，**不是中国大陆家庭 Wi-Fi，不是大陆移动数据，不是中国大陆直连**；与 K6.20 桌面探测环境一致。

### D1.3 听音人员与测试电视

| 资源 | 状态 | 依据 |
|---|---|---|
| 独立听音人员 | **NOT_RUN / RESOURCE_BLOCKED** | 本机无法自动确认是否有人力安排；须外部提供 |
| 测试电视 | **NOT_RUN / RESOURCE_BLOCKED** | 本机无法自动确认；且无 Android 设备可投屏 |

### D1.4 APK 产物核查

| 产物 | 大小（字节） | SHA-256 | 签名与核验 |
|---|---|---|---|
| `androidApp/build/outputs/apk/debug/androidApp-debug.apk` | 37,715,164 | `8499edd066d21d44cf71da05b4576f6982c8a805bb9229b9675e6592411b8611` | debug 签名；未真机安装 |
| `androidApp/build/outputs/apk/release/androidApp-release.apk` | 10,489,762 | `0c1cea4dba4179c9ef7654540a9bd8ede8e521ccf1e0d576899c9bd7d3aac5bf` | 仓库外测试 keystore（`~/.fuo-signing/k6-18-test.jks`，未提交）；`docs/evidence/k6-20/build-report.txt` 记载 `apksigner verify: Verifies`（v2=true，1 signer）；**非正式发布签名，未真机运行** |

**D1 总判定：RESOURCE_BLOCKED**（缺 Android 实体手机、缺大陆家庭 Wi-Fi、缺大陆移动数据、经代理出网、听音人员与测试电视无法确认）。

## D2 16 项真机测试清单与状态

所有项目均**未在 Android 实体手机执行**；状态统一为 `RESOURCE_BLOCKED`（资源缺失）或 `NOT_RUN`（未执行/代码缺口），**无一项 PASS/FAIL 来自真机**。

| # | 真机测试项 | 状态 | 依据 / 阻塞原因 |
|---|---|---|---|
| 1 | 新安装安装 Debug APK 并冷启动，无导入脚本、无技术配置 | RESOURCE_BLOCKED | `adb devices -l` 为空；APK 存在但未安装 |
| 2 | 新安装默认启用来源集合核验（应为 17 个，`DEFAULT_ENABLED_PROVIDER_IDS`） | RESOURCE_BLOCKED | 代码层已核实 17（`AppSettingsContracts.kt:267`）；真机首次启动持久化未测 |
| 3 | 搜索「周杰伦」，确认歌曲身份（歌名/歌手/版本）正确 | RESOURCE_BLOCKED | 无真机；口径 A 逐条身份命中 `NOT_RUN`（见 C2 报告） |
| 4 | 搜索「陈奕迅/邓紫棋/林俊杰/五月天/朴树/毛不易」，确认身份 | RESOURCE_BLOCKED | 无真机；口径 A 逐条实测 `NOT_RUN` |
| 5 | 搜索「近期热门中文歌曲」，确认身份与结果呈现 | RESOURCE_BLOCKED | 无真机；口径 A 逐条实测 `NOT_RUN` |
| 6 | 点击播放，由听音人员确认**实际出声**、完整、非试听、不断流 | RESOURCE_BLOCKED | 无真机、无听音人员、无大陆直连；HTTP 200/206 与播放器 READY 不得冒充出声 |
| 7 | 播放中上游失败时自动切源/多线路回退 | RESOURCE_BLOCKED | 代码有 `AggregateScheduler`/`CrossProviderPlaybackFailover`；默认无有效可播候选且无真机 |
| 8 | 播放页面歌词自动匹配与同步 | RESOURCE_BLOCKED | 代码有 `lyricsAssociations`；真机链路 `NOT_RUN` |
| 9 | 收藏歌曲/歌单并在「我的-收藏」可见 | RESOURCE_BLOCKED | 收藏入口存在；真机操作 `NOT_RUN` |
| 10 | 不可播卡片「在官方音乐平台打开」点击拉起官方 App/网页 | RESOURCE_BLOCKED | 链接生成与白名单有单测；真机 `UriHandler.openUri` 未验证 |
| 11 | 无严格身份命中时提供「去官方平台搜索」并让用户主动选平台 | RESOURCE_BLOCKED + 代码缺口 | `SearchScreen.kt:990-997` 无全局入口（见 C 报告 4.2）；即使有真机亦无可测入口 |
| 12 | 连续播放 30 分钟稳定性、发热、内存与后台保活 | RESOURCE_BLOCKED | 无真机、无听音人员 |
| 13 | 锁屏/切换 App/蓝牙耳机场景播放 | RESOURCE_BLOCKED | 无真机、无蓝牙音频设备 |
| 14 | 投屏到测试电视（DLNA/Cast） | RESOURCE_BLOCKED | 无测试电视、无真机 |
| 15 | 老用户升级迁移：用户关闭状态不被覆盖、不静默开启 B 类 | RESOURCE_BLOCKED | 代码与单测（`ProviderDefaultsMigrationTest` 等）通过；真机升级路径未测 |
| 16 | 设置损坏恢复与「全部音源关闭」不回退默认集 | RESOURCE_BLOCKED | 代码 `conservativeRecoverySettings` 与单测通过；真机持久化恢复未测 |

## D3 中国大陆家庭 Wi-Fi 验收

| 项 | 状态 | 依据 |
|---|---|---|
| 真实中国大陆家庭 Wi-Fi 接入 | **RESOURCE_BLOCKED** | `Get-NetAdapter` 无 Wi-Fi 适配器；本机为 `dev.internal` 企业有线以太网 |
| 无代理直连出网 | **RESOURCE_BLOCKED** | `127.0.0.1:7897` 与 `HTTP(S)_PROXY=127.0.0.1:57349` 存在，经代理出网 |
| 家庭 Wi-Fi 下真机搜索/播放/出声 | **NOT_RUN** | 无 Android 实体手机、无听音人员、无合法测试素材 |
| 家庭 Wi-Fi 下默认零配置完整播放成功率 | **NOT_RUN** | 同上；不得用桌面经代理探测数字替代 |

**D3 结论：RESOURCE_BLOCKED / NOT_RUN**。严禁把公司内网写成家庭网络、把代理出网写成大陆直连。

## D4 中国大陆移动数据验收

| 项 | 状态 | 依据 |
|---|---|---|
| 真实中国大陆 SIM 移动数据 | **RESOURCE_BLOCKED** | 无蜂窝适配器/SIM 接口，无 Android 实体手机 |
| 移动数据下 adb 网络切换与关闭 Wi-Fi 验证 | **RESOURCE_BLOCKED** | `adb devices -l` 为空 |
| 移动数据下真机搜索/播放/出声与流量消耗 | **NOT_RUN** | 无真机、无听音人员、无大陆 SIM |

**D4 结论：RESOURCE_BLOCKED / NOT_RUN**。

## D5 200 首固定测试集保留与核心真机样本子集建议

### 5.1 固定测试集完整保留（PASS）

- 基线测试集：`docs/evidence/k6-20/chinese-query-set-200.csv`（200 条，E1-001..E1-112 为 K6.19 原始样本原样保留，E2-001..E2-088 为 K6.20 新增）。
- K6.21 目录副本 `docs/evidence/k6-21/chinese-query-set-200.csv` 与基线文件 SHA-256 完全一致：`390606f3c8d97cab1b4eb0ec42217765ed7e75c0aa788b835fddcd8b4bded706`。
- **未删除任何失败样本、未修改成功标准、未重挑易播歌曲**；200 条完整口径（严格身份命中 179/200、完整可播 176/200、现代中文流行 52/54）保持不变。
- 真机复跑 200 条：**NOT_RUN / RESOURCE_BLOCKED**。

### 5.2 建议的核心真机样本子集（仅建议，不改动测试集）

在具备真机与大陆直连网络后，建议优先执行以下代表性样本（**从 200 条中按原 caseId 抽取，不新增、不改写、不剔除失败样本**）：

| 类别 | 建议 caseId | 用途 |
|---|---|---|
| 目标歌手（7 位各 1 首） | E1-002 晴天 周杰伦、E1-011 十年 陈奕迅、E1-040 泡沫 邓紫棋、E1-037 修炼爱情 林俊杰、E1-035 突然好想你 五月天、E1-001 平凡之路 朴树、E1-022 消愁 毛不易 | 覆盖 C2 七个重点歌手，验证真实身份与出声 |
| 现代中文流行代表 | E2-002 光年之外 邓紫棋、E2-005 孤勇者 陈奕迅、E2-073 干杯 五月天 | 覆盖近年热门中文歌曲 |
| 已知技术不可完整播放（保留失败样本） | E1-085 潇洒走一回 叶倩文（仅试听片段）、E2-024 半生雪 是七叔呢、E2-056 阿刁 张韶涵 | 验证不把试听当完整、不可播兜底与官方跳转 |
| 无严格身份命中代表（保留失败样本） | E1-088 周杰伦（歌手名查询）、E1-087 火红的萨日朗 乌兰图雅、E2-023 踏山河 是七叔呢 | 验证不伪造卡片、空结果与官方搜索出口 |
| 多线路与自动切源 | E1-001（5 条独立完整线路）、E1-005 七里香（E1 中仅 vkeys 单线） | 验证回退与单点风险 |
| 迁移与默认策略 | 非 200 集，真机首次安装/升级路径 | 验证默认 17 来源、用户关闭不复活 |

## 6. 绝对纪律自检

- **没有真机就不宣布真机通过**：`adb devices -l` 为空，D2 16 项与 D3/D4 全部 RESOURCE_BLOCKED / NOT_RUN。
- **没有大陆直连就不宣布大陆网络通过**：本机 `dev.internal` 企业有线以太网 + `127.0.0.1` 本地代理，D3/D4 不通过。
- **不把经代理出网写成大陆直连**：已在 D1 明确标注代理事实与出网路径。
- **不以 Desktop 冒充 Android、不以公司网络冒充家庭网络、不以 HTTP 200/播放器 READY 冒充实际出声**：本报告未引用桌面探测数字作为真机结论。
- **证据脱敏**：不含客户端 IP、真实播放 URL query/vkey、Cookie、Token；仅保留本地回环代理地址用于说明出网路径。
- **未修改任何生产代码与历史报告**；仅写入本阶段 5 个独占输出文件。

## 7. 解除阻塞条件

1. 接入一台中国大陆在售 Android 实体手机（`adb devices -l` 可见）。
2. 在真实中国大陆家庭 Wi-Fi（关闭代理、直连）下完成 D3 与 D2 核心样本出声验收。
3. 在真实中国大陆 SIM 移动数据（关闭 Wi-Fi 与代理）下完成 D4 出声与流量验收。
4. 安排独立听音人员，使用合法授权/自有测试素材，逐项回填 PASS/FAIL 与脱敏证据。
5. 在解除 NO-GO 前，先解决 C 报告指出的根本缺口：获得 A 类合法中文现代流行来源并默认启用，并补齐无严格身份命中时的官方平台搜索出口。
