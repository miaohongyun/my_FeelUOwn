# 文档索引

按「想知道什么」查找，而不是按文件名。用户操作说明在仓库根目录的 [USAGE.md](../USAGE.md)。

## 我想使用这个应用

| 文档 | 内容 |
| --- | --- |
| [USAGE.md](../USAGE.md) | 安装、首次启动、音源与账号、播放、无损增强、下载、投屏、本地音乐、识曲、歌单迁移、故障排查 |
| [FUOEVOLVE_PRIVATE_MUSIC_FIRST_PATCH.md](FUOEVOLVE_PRIVATE_MUSIC_FIRST_PATCH.md) | 私人音乐改造第一阶段的变更范围与兼容性说明 |

## 我想了解这轮私人改造做了什么

| 文档 | 内容 |
| --- | --- |
| [personal-music-roadmap.zh-CN.md](personal-music-roadmap.zh-CN.md) | 改造目标、已落地代码、双向版本匹配、账户音质探测、统一音质模型、受控音源目录与脚本自动更新、验证记录 |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 阶段 E0–E2 社区音源全量候选台账：来源取证、SHA-256、静态审查、长青/Fish/Flower/聚合/插件生态结论 |
| [source-readiness-audit.zh-CN.md](source-readiness-audit.zh-CN.md) | 阶段 K0 来源就绪度审计：Jamendo/Internet Archive/Subsonic 授权四权分离、中国大陆网络直连实测、七级真实能力、默认候选结论 |
| [jamendo-playback-verification.zh-CN.md](jamendo-playback-verification.zh-CN.md) | 阶段 K1 Jamendo 正式播放闭环：Desktop libmpv 真实解码 >30s 证据、曲目 ID 关联、中国大陆网络矩阵、K2 许可边界 |
| [jamendo-cn-device-network-acceptance.zh-CN.md](jamendo-cn-device-network-acceptance.zh-CN.md) | 阶段 K1.1/K1.2 中国大陆设备与网络验收：Android 真机/家庭宽带/移动数据 NOT_RUN、resolve 重试审计、空结果率观测与估算订正、K1.2 五项真实资源缺口与取得安排 |
| [k2-product-readiness-audit.zh-CN.md](k2-product-readiness-audit.zh-CN.md) | 阶段 K2 产品功能盘点与发布候选审计：17 模块成熟度、结构化许可模型+下载门控、全量质量门禁（2008 项 0 失败）、12 问最终审计 |
| [release-candidate-checklist.zh-CN.md](release-candidate-checklist.zh-CN.md) | 阶段 K2 发布候选清单：已完成能力、构建产物 SHA256、Release 签名/Windows 包 BLOCKED、已知限制、K3 冻结交接 |
| [k3-real-device-cn-acceptance.zh-CN.md](k3-real-device-cn-acceptance.zh-CN.md) | 阶段 K3 冻结版本真实验收：APK SHA256 四重核验、Release 签名独立门禁、真机/家庭宽带/SIM/听音资源缺失 NOT_RUN、阶段未完成判定 |
| [k4-release-artifact-and-test-resources.zh-CN.md](k4-release-artifact-and-test-resources.zh-CN.md) | 阶段 K4 正式发布制品与真实验收资源落实：签名环境/Release 构建 BLOCKED、真机/家庭宽带/SIM/真人 BLOCKED、K3_READY=BLOCKED、解除条件与十二问结论 |
| [k5-release-and-real-world-acceptance.zh-CN.md](k5-release-and-real-world-acceptance.zh-CN.md) | 阶段 K5 正式 Release 交付与真实验收：五类资源门禁现查全 BLOCKED、K5_RESOURCE_GATE=BLOCKED、九级验证全 NOT_RUN、K5_FINAL=BLOCKED、解除条件 |
| [personal-download-license-audit.zh-CN.md](personal-download-license-audit.zh-CN.md) | 阶段 K5-D 个人下载许可审计：TrackLicense 逐曲决策模型、Feature+Repository 双层门禁、Android/Desktop 恢复许可重查、Jamendo 六种 CC 精确识别（下载保持 UNKNOWN）、UI 三态、PERSONAL_DOWNLOAD=PARTIAL |
| [k5-android-real-device-acceptance.zh-CN.md](k5-android-real-device-acceptance.zh-CN.md) | 阶段 K5-R1 最新代码基线构建与真机验收：远端 79df161 干净构建 Debug APK 产物核验、真机/网络/听音项 NOT_RUN（用户自测）、RELEASE_SIGNING=BLOCKED |
| [k6-1-quarantine-probe.zh-CN.md](k6-1-quarantine-probe.zh-CN.md) | 阶段 K6.1 / K6.1.1 社区音源隔离兼容性探测器：MockEngine 零真实网络、13 候选逐项结论（12 个字节缺失且 `static=NOT_RUN`、玉宁熙 RUNTIME_COMPATIBLE）、K6.1.1 修复未扫描语义/异常脱敏/取消传播/模型移出生产源集、已知限制 |
| [k6-2-candidate-audit.zh-CN.md](k6-2-candidate-audit.zh-CN.md) | 阶段 K6.2 候选目录对齐与来源取证：13 候选只读审计区与远端清单隔离、8 个真实字节与 6 项 SHA 复核、主来源 `shellsec/lx-music-source` 404、音乐下载器 V6 oversized 阻断、静态审查真实结论 |
| [k6-2-3-intent-migration-and-all-disabled-ux.zh-CN.md](k6-2-3-intent-migration-and-all-disabled-ux.zh-CN.md) | 阶段 K6.2.3 用户启用意图迁移补强与全关闭体验：历史默认集基线（不把 jamendo 推断为禁用）、enabled/userDisabled 互斥清洗、设置损坏备份恢复与保守重置、分享链接确认后临时打开、全部音源关闭搜索空状态与直达音源设置 |
| [k6-2-3-1-snapshot-migration-and-share-chain.zh-CN.md](k6-2-3-1-snapshot-migration-and-share-chain.zh-CN.md) | 阶段 K6.2.3.1 旧快照自定义集合迁移纠偏与分享链接真实调用链验收：7 行迁移矩阵、新旧字段优先级、写盘读回迁移幂等、临时打开失败反馈、重复确认防重、13 候选状态不变 |
| [k6-3-source-provenance.zh-CN.md](k6-3-source-provenance.zh-CN.md) | 阶段 K6.3 13 项来源取证：作者/镜像/教程分级、8 份字节 SHA、5 项缺失说明、许可与风险逐项结论 |
| [k6-3-changqing-remediation.zh-CN.md](k6-3-changqing-remediation.zh-CN.md) | 阶段 K6.3 长青 P0 专项：上游未混淆版本调查、会员绕过边界、合法替代路线与 `LEGAL_ALTERNATIVE_FEASIBLE` 结论 |
| [k6-3-v6-complete-audit.zh-CN.md](k6-3-v6-complete-audit.zh-CN.md) | 阶段 K6.3 V6 完整静态审计：1.82MB 分块 100% 覆盖、59,199 处混淆、2 处会员风险、域名片段不可信、状态由 NEEDS_REVIEW 升级 BLOCKED |
| [k6-3-yiyin-domain-audit.zh-CN.md](k6-3-yiyin-domain-audit.zh-CN.md) | 阶段 K6.3 忆音域名独立审查：`music.3e0.cn` DNS/WHOIS/ESA 522、脚本请求逐项对照、SSRF 边界、维持 NEEDS_REVIEW |
| [k6-3-admission-roadmap.zh-CN.md](k6-3-admission-roadmap.zh-CN.md) | 阶段 K6.3 准入矩阵：13 项路线、六个 BLOCKED 独立整改、默认启用规则、架构缺口与 K6.4/K6.5/K6.6 依赖 |
| [k6-2-2-user-intent-and-admission.zh-CN.md](k6-2-2-user-intent-and-admission.zh-CN.md) | 阶段 K6.2.2 用户启用意图持久化与准入状态纠偏：新增用户控制标记与明确关闭名单、空集合合法化、lxscript 安装不再覆盖用户关闭、V6/忆音由 BLOCKED 改判 NEEDS_REVIEW |
| [k6-2-1-static-reaudit.zh-CN.md](k6-2-1-static-reaudit.zh-CN.md) | 阶段 K6.2.1 静态审查纠偏：域名白名单自授权缺陷修复、K6.2 三个 CLEAN 结论全部推翻、结构化混淆与内嵌凭据检测、13 状态准入链、13 项默认启用资格、默认 Provider 架构检查与四个设置缺陷 |
| [cast-dlna.zh-CN.md](cast-dlna.zh-CN.md) | 投屏模块的分层、SSDP/SOAP 链路、连播判定、代理流、手机静音、已知限制 |

## 我想改架构

| 文档 | 内容 |
| --- | --- |
| [architecture.md](architecture.md) | 编译期与所有权边界总览（P2–P5 之后） |
| [app-shell-architecture.md](app-shell-architecture.md) | 应用外壳：状态归属、展示接线、返回协调、平台能力 |
| [p0-architecture-migration.md](p0-architecture-migration.md) | P0 低风险结构调整 |
| [p2-architecture-roadmap.md](p2-architecture-roadmap.md) | P2：从宽控制器门面到 app / feature / playback 所有权 |
| [p4-architecture-roadmap.md](p4-architecture-roadmap.md) | P4：削减 `:shared` 这个集成单体 |
| [p5-provider-modularization.md](p5-provider-modularization.md) | P5：音源编译期模块化（非运行期插件发现） |
| [player-controller-refactor.md](player-controller-refactor.md) | `FuoPlayerController` 兼容门面的渐进迁移 |
| [playback-logical-resolved-boundary.md](playback-logical-resolved-boundary.md) | 逻辑曲目与已解析播放源的身份分离 |
| [playback-state-consistency.md](playback-state-consistency.md) | 播放状态必须成立的不变量 |

## 我想发布或打包

| 文档 | 内容 |
| --- | --- |
| [desktop-foundation.md](desktop-foundation.md) | 桌面端架构基线（Windows / macOS / Linux） |
| [desktop-packaging.md](desktop-packaging.md) | Nucleus/Tao + GraalVM Native Image 打包 |
| [aur-publishing.md](aur-publishing.md) | AUR 双包（源码构建 / 二进制重打包）发布 |
| [app-links.md](app-links.md) | GitHub Pages 资源深链 |

## 我想改界面

| 文档 | 内容 |
| --- | --- |
| [refined-expressive-design-system.md](refined-expressive-design-system.md) | 视觉语义：颜色、形状、层次，不覆盖用户主题 |
| [ui-motion-system.md](ui-motion-system.md) | Material 3 Expressive 动效的使用范围 |
| [provider-brand-icons.md](provider-brand-icons.md) | 音源品牌图标：本地内置、统一圆角、运行时不拉第三方图 |

## 我想了解某个功能

| 文档 | 内容 |
| --- | --- |
| [playlist-migration.md](playlist-migration.md) | 歌单迁移流程、持久化与检查点、各平台后台能力 |
| [listening-history-roadmap.md](listening-history-roadmap.md) | 听歌历史与统计的规划 |
| [cast-dlna.zh-CN.md](cast-dlna.zh-CN.md) | 投屏实现与排障 |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 社区音源全量台账、静态审查、LX模拟验证、阶段 F 真实网络验证（含失败请求/错误码/域名拒绝） |
| [lx-action-protocol-audit.zh-CN.md](lx-action-protocol-audit.zh-CN.md) | LX Runtime action 协议与搜索调用链审计（G0：协议无 search / 桥层兼容但产品无调用链 / 能力矩阵） |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 追加 G1 合规候选（§13）/ G2 MusicFree 来源发现与受控适配层（§14） |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 阶段 I CommonJS 兼容性/Node 子集/沙箱边界/真实插件验证（§22），含封送与 maxStackSize 旧结论修正 |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 阶段 J0 Gateway 网络出口整改（§23）：重定向/流式限额/axios 编码/SHA 绑定/DNS 审查 |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 阶段 J1（收窄）Gateway 共用网络底座真实验证（§24）：真实 Ktor OkHttp 对照实验 + cancel 缺口修复 |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 阶段 J1.1 BodyStream 异常语义与生命周期修复（§25）：异常不再吞成 EOF + 串行契约 + 生命周期 |
| [community-source-audit.zh-CN.md](community-source-audit.zh-CN.md) | 阶段 J2 单一音源 Audiomack 真实搜索接入（§26）：正式 Provider/真实搜索/模型映射/验证等级 |

## 阅读顺序建议

- 第一次接触代码库：`architecture.md` → `app-shell-architecture.md` → 目标功能所在 `feature/*` 模块。
- 只关心私人改造：`personal-music-roadmap.zh-CN.md` → `cast-dlna.zh-CN.md`。
- 只关心发布：`desktop-packaging.md` 或 `aur-publishing.md`。
