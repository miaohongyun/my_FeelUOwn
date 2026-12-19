# K6.10 · 忆音目标就绪度报告

## 1. 结论

忆音目标在 K6.8 / K6.9 只做到“已注册、曾完成桌面真实搜索/重取/解码”，K6.10 权利准入收紧后，其替代 Provider `yiyin-chinesepop` 在现代中文人声流行上的真实可播放为 0。因此目标状态改为 `PARTIAL`，不再称为完整目标，也不在新安装默认启用。

## 2. 真实证据

| 项目 | 结果 |
|---|---|
| 真实搜索 | 命中 1 条 `YuZhongping-YuSheng-2026` |
| 元数据复核 | 4 个文件全部 `RIGHTS_UNVERIFIED` / `IaRightsBasis.UNVERIFIED` |
| 证据 | `archive.org/metadata/YuZhongping-YuSheng-2026`：creator「余忠平」，uploader `pingko2013@gmail.com`，CC BY 4.0，仅有上游许可元数据，未核实作者本人发布或授权链 |
| 音频请求 | 未发起（隔离条目不进入普通播放结果） |
| 真实可播放 | 0 |

17 条中文真实查询（`k6-10-chinese-playable-coverage-report.zh-CN.md`）中，“余生”是唯一命中现代中文人声流行的查询，仍被隔离；周杰伦、王菲、彭羚、张学友等商业作品无授权来源或无结果。

## 3. 代码与配置整改

- `K67TargetStage` 新增 `PARTIAL`；`K610TargetProgressMatrix` 的 `yiyin` 记录为 `PARTIAL`，`defaultEnabledProviderIds=emptyList()`，`verification` 只含 `MOCK_TESTS` 与 `REAL_SEARCH`，不含 `REAL_AUDIO_RESPONSE` / `REAL_DECODE`，不含设备和大陆网络证据。
- `DEFAULT_ENABLED_PROVIDER_IDS` 从 19 降为 17：`yiyin-chinesepop` 与 `xinghai-historical` 不再进入新安装默认启用集合；两者仍保留生产注册、Factory 与默认顺序，用户可显式开启。
- `DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS` 将这两个零可播放来源排在默认搜索末尾；老用户如果已经启用它们，默认搜索仍包含但优先级降低；用户显式指定 `searchProviderIds` 时尊重其顺序。
- 迁移语义不变：`CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION` 仍为 6，`PROVIDER_DEFAULTS_ADDED_IN_V1..V6` 保持原样；v6 老用户已启用的忆音/星海不会被自动关闭，显式关闭不回补，全关保持全关，自定义集合不覆盖。

## 4. 测试

- `K610CommunityProviderRegistrationTest`：13 目标保留、2 个 PARTIAL、真实可播放条目不声明音频/解码证据、默认集合 17、默认顺序 21、v6 迁移基线不变、历史准入恒空。
- `SearchProviderSelectionTest`：默认搜索把零可播放来源排到最后；显式搜索选择不被重排；全关仍为空；关闭的来源仍不参与搜索。
- `ProviderDefaultsMigrationTest`：v6 用户保留既有启用项；显式关闭/全关/自定义集合不因 K6.10 改动被改写。
- `DefaultProviderConfigurationTest` / `K66~K69ProviderDefaultsRepositoryTest`：新安装 17 个默认源；v5 两个来源仍保留在迁移常量中供老用户使用，但不进入新安装默认集。

## 5. 后续条件

忆音从 PARTIAL 提升为完整目标，必须同时满足：找到创作者本人发布或可核实授权的中文流行曲目；真实搜索命中、URL 重取、Range 206 音频响应与桌面解码通过；逐曲权利证据完整；独立测试与默认迁移测试通过。在此之前不提升默认优先级，不把空结果 Provider 排在默认搜索前列。

## 6. 边界

不把历史 `STATIC_NEEDS_REVIEW` 脚本当成已放行；不使用代理成功冒充大陆直连；不把历史录音、器乐或 30 秒试听冒充现代中文流行。
