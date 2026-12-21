# K6.15 下载与离线音乐完整链路

## 1. 安全边界

- `evaluateDownloadPermission()` 仍是下载权限的唯一业务判断入口；`download(track)`、`download(track, payload)`、`restart`、`runTask` 全部先检查。
- 没有把 `UNKNOWN` 许可改为允许下载；没有因播放成功就推定下载许可。
- 继续校验 ETag/Last-Modified + `If-Range` + `Content-Range` 断点续传条件，FLAC 容器校验保留。

## 2. 已修复的可靠性问题

| 问题 | 修复 |
| --- | --- |
| `downloads.json` / `download_tasks.json` 单条损坏导致整个启动失败 | 文件级 JSON 损坏时备份为 `.corrupt` 并返回空；单条记录损坏则跳过并记日志，不删除原文件 |
| 索引写入中途被杀导致半截 JSON | 抽出 `DownloadFileSupport.writeTextAtomically()`：同目录临时文件 + `fd.sync()` + rename |
| `deleteTask(taskId, deleteFile=false)` 删除了记录但保留文件 | 现在保留 `records` 条目，只移除任务；`deleteFile=true` 才删除记录与实体文件 |
| `DownloadRecord` 丢失 providerId/providerName/license/quality | 全部持久化并在读取时恢复 |
| ID3 写入使用 `readBytes()` 把整首歌读入内存 | `DownloadFileSupport.prependId3Tag()` 用 64KB 缓冲流式复制，跳过旧 ID3 标签后原子替换 |
| 写入目标文件字节数不匹配未被发现 | `copyToTarget()` 校验写入字节数，不符则抛中文错误并清理 |
| 离线资产清单不记录已核验音质 | `toOfflineAsset()` 写入 `audioQuality` |
| 离线资产异步 `apply()` 可能在进程退出后丢失 | 离线资产与搜索历史改为同步 `commit()` |

## 3. 测试与实测

- `DownloadFileSupportTest`：原子写无残留临时文件、损坏索引备份、ID3 前置替换且不整文件加载、非标签文件返回 0。
- `K615PerformanceEvidenceTest`：32MB 文件 ID3 前置写入实测耗时见 `k6-15-performance-and-resources.zh-CN.md`。
- 全量测试与 Android 单元测试日志：`docs/evidence/k6-15/all-tests.log`、`android-unit-tests.log`。

## 4. 未做/未证明

- 本阶段没有真实网络完整下载落盘验收；历史证据只有 Range 206 与解码 10 秒，不能冒充完整曲目下载。
- 下载目录权限撤销、MediaStore pending 写入失败清理、存储不足提示仍需设备侧专项。
- 不删除用户已有下载文件；损坏索引只备份、跳过，不做自动清理。
