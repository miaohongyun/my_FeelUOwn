# K6.16 下载文件与索引安全

## 1. 审计结论

K6.15 抽出的 `DownloadFileSupport` 存在三个真实缺陷，均已复现并修复：

1. `backupCorrupt()` 先把已有的同名 `.corrupt` 删除再改名，连续损坏会覆盖历史证据；
2. `id3v2TagLength()` 把超过文件长度的声明长度直接 `coerceAtMost(file.length())`，可能把整首音频当作旧标签跳过；
3. `replaceFile()` 的兜底分支先删除目标文件再重命名临时文件，替换失败会丢失唯一原文件。

## 2. 修复后的实际行为

- **损坏备份**：唯一文件名 `.corrupt.<yyyyMMdd'T'HHmmssSSS>.<递增编号>`，连续备份互不覆盖；改名失败返回 `CorruptBackupStatus.FAILED`，原文件保持原样；日志只记录简短原因，不回显路径。返回 `CorruptBackupResult.status` 供调用方识别。
- **ID3 头部校验**：校验 `ID3` 标识、主版本 2–4、保留标志位、footer 标志、synchsafe 每个字节最高位为 0、声明长度（含 footer）不超过文件实际长度。任何异常返回 0，音频主体不会被跳过。流式复制 64KB 缓冲，不把整首歌读入内存。
- **原子替换**：优先 `ATOMIC_MOVE`；不支持时 `REPLACE_EXISTING` 覆盖；最后手段先把原文件改名为 `.replace-bak`，写入成功后删除备份，失败则恢复备份。返回 `ATOMIC / NON_ATOMIC_REPLACE / BACKUP_RECOVERED` 区分实际方式；拒绝把目录当成替换目标；失败时清理临时文件。
- **启动读取**：`readIndexArray()` 捕获损坏备份状态并记录到日志，返回 null 后由上层按空索引处理，原文件仍在磁盘上。

## 3. 测试证据

`DownloadFileSupportTest`（19 项）覆盖：第一次/第二次损坏备份、两份备份内容不同、旧备份存在仍保留、备份改名失败原文件不丢、多次启动读取损坏索引、正常/无标签/超长声明/非法 synchsafe/footer/文件过短/临时写入失败、原子替换目标不存在/已存在/目录目标/替换失败/写入失败后无临时残留。

测试日志：`docs/evidence/k6-16/android-unit-tests.log`。

## 4. 未做/边界

- 不做真实设备存储满、权限撤销的实测；本阶段只验证 JVM 文件系统上的失败路径。
- `evaluateDownloadPermission()` 仍是下载权限唯一业务入口，本次未改动任何许可规则。
