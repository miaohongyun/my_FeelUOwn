# K6.15 最终验收

核心判断标准：**用户能否在 Android 上可靠地搜索、播放、管理本地音乐、下载有权下载的歌曲，并在应用重启或异常后继续正常使用。**

## 1. 十项验收条件

| # | 条件 | 结论 | 证据 |
| --- | --- | --- | --- |
| 1 | K6.15-A 生产链路审计先于修改，区分已接线/部分页面/仅模型/异常边界 | PASS | `k6-15-production-audit.zh-CN.md` |
| 2 | 统一搜索按范围与启用集合过滤，关闭来源不回退；候选上限代码/测试/文档一致为 8；不会切换到同名不同录音 | PASS | `k6-15-search-and-playback.zh-CN.md`、相关测试 XML |
| 3 | Android 播放体验收口：停止清理、暂停后预加载不拉起、错误文案脱敏、恢复版本兼容 | PASS | `k6-15-android-playback-experience.zh-CN.md` |
| 4 | 下载与离线链路：`evaluateDownloadPermission()` 唯一入口，索引损坏可恢复，原子写，流式 ID3，权限未放宽 | PASS | `k6-15-download-and-offline.zh-CN.md` |
| 5 | 本地音乐与歌单完整性：重命名/排序/收藏/本地歌曲入歌单，数据不错误关联 | PASS（设备侧专项除外） | `k6-15-local-library-and-playlist.zh-CN.md` |
| 6 | 持久化与异常恢复：设置、历史、队列、下载索引、歌单、离线资产不静默丢失用户数据 | PASS（设备强杀专项除外） | `k6-15-persistence-and-recovery.zh-CN.md` |
| 7 | 统一用户体验：普通用户不接触 Provider/Resolver/Payload/SHA/ISRC 等内部概念 | PASS | `k6-15-user-experience.zh-CN.md`、`UserFacingErrorMessagesTest` |
| 8 | 全量 allTests、Android 单元测试、Android Debug APK 构建、关键链路集成测试通过 | PASS | `k6-15-test-and-build.zh-CN.md` |
| 9 | 性能与资源检查用实测数据，不估算、不把 JVM 数据冒充真机 | PASS | `k6-15-performance-and-resources.zh-CN.md`、`performance-measurements.md` |
| 10 | 至少 10 份报告 + `docs/evidence/k6-15/` + manifest；工作分支小步提交、工作区 clean、已推送；不推 master | PASS | 本报告、manifest、Git 提交记录 |

## 2. 工程 GO / 曲库 GO 分开判断

- **工程 GO**：所有上述工程条件通过，3,528 次测试执行 0 失败/错误/跳过，Android Debug APK 36 MB 构建通过，iOS 共享代码编译通过。
- **曲库 PARTIAL（非 GO）**：本阶段按任务书不新增第三方 Provider、不新增真实中文歌曲、不做商务合作；现代中文流行真实可播放覆盖仍为 0，墨澜仍为 `NOT_IMPLEMENTED`。不能用工程测试通过代替曲库完成度。

## 3. 明确未做

- 真机、模拟器、adb、设备抓包、设备 Wi-Fi/移动数据切换、中国大陆直连网络、App 持续播放验收：留到 K6.18。
- 真实网络完整下载落盘、设备级强杀/断电恢复、MediaStore 权限撤销：本阶段无证据，不宣称通过。
- 不修改 master、不合并分支；只推送 `work/android-community-discovery`。
- 不删除用户已有本地音乐、下载文件、歌单或播放记录；不绕过会员/登录/DRM/付费；未把未验证音频标记为无损母带。

## 4. 提交与推送

- 本阶段按“小步提交”分为代码修复、搜索队列收口、报告与证据、manifest 回填等提交。
- 最终 HEAD、远端一致性与工作区状态以最终回答及 `git log` 为准；manifest 中的 `gitHead` 记录生成时的提交。
