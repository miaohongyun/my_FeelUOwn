package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.2 重点审计目录的语义测试。
 *
 * 只验证台账/取证数据自身的一致性与安全不变量，不依赖网络：
 * - 13 条必须齐全、稳定、唯一；
 * - 没取得字节就不能有 SHA/大小；没有台账基准就不能声称 SHA 一致；
 * - 已 BLOCK 的候选不能因为重新取得文件被升级；
 * - 历史 LX 证据必须标注为历史。
 */
class CommunityAuditCatalogTest {

    @Test
    fun thirteenFocusCandidatesArePresentAndUnique() {
        val entries = CommunityAuditCatalog.focusEntries()
        assertEquals(13, entries.size, "重点审计候选必须完整 13 条")
        assertEquals(13, CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.size)
        assertEquals(
            CommunityAuditCatalog.FOCUS_CANDIDATE_IDS,
            entries.map { it.candidateId },
            "顺序必须与固定清单一致",
        )
        assertTrue(CommunityAuditCatalog.missingFocusIds().isEmpty(), "不得有缺登记的候选")
        assertTrue(CommunityAuditCatalog.duplicateFocusIds().isEmpty(), "不得有重复 candidateId")
    }

    @Test
    fun everyFocusCandidateHasItsOwnK62Record() {
        val focus = CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.toSet()
        assertEquals(focus, CommunityAuditCatalog.k62Records.keys, "K6.2 记录必须与 13 条一一对应")
        CommunityAuditCatalog.focusEntries().forEach { entry ->
            assertEquals(entry.candidateId, entry.k62.candidateId, "记录不得错配到别的候选")
        }
    }

    @Test
    fun obtainedBytesAlwaysCarryComputedHashAndSize() {
        CommunityAuditCatalog.k62Records.values
            .filter { it.obtainedBytes != null }
            .forEach { record ->
                assertTrue(record.obtainedBytes!! > 0, "${record.candidateId} 字节数必须为正")
                val sha = record.actualSha256
                assertNotNull(sha, "${record.candidateId} 取得字节却没有计算 SHA")
                assertTrue(isSha256Hex(sha), "${record.candidateId} 的 SHA 不是 64 位 hex: $sha")
            }
    }

    @Test
    fun missingSourceRecordsNeverFabricateBytesOrHash() {
        CommunityAuditCatalog.k62Records.values
            .filter { it.outcome == K62Outcome.SOURCE_NOT_FOUND }
            .forEach { record ->
                assertNull(record.obtainedBytes, "${record.candidateId} 未取得来源却记录了字节数")
                assertNull(record.actualSha256, "${record.candidateId} 未取得来源却记录了 SHA")
                assertNull(record.sourceUrlUsed, "${record.candidateId} 未取得来源却记录了下载地址")
            }
    }

    @Test
    fun shaIsNeverClaimedVerifiedWithoutALedgerBaseline() {
        CommunityAuditCatalog.k62Records.values.forEach { record ->
            if (record.shaMatchesLedger == true) {
                val expected = record.expectedSha256
                val actual = record.actualSha256
                assertNotNull(expected, "${record.candidateId} 声称 SHA 一致却没有台账基准")
                assertNotNull(actual, "${record.candidateId} 声称 SHA 一致却没有实际值")
                assertTrue(expected.equals(actual, ignoreCase = true), "${record.candidateId} 的 SHA 实际不一致")
            }
            if (record.expectedSha256 == null) {
                assertNull(record.shaMatchesLedger, "${record.candidateId} 无基准却给出了一致/不一致结论")
            }
        }
    }

    @Test
    fun blockedCandidatesAreNotUpgradedByReacquisition() {
        // 这些候选在本阶段重新取得了字节（SHA 一致），但历史 BLOCK/OBFUSCATE 不得因此解除。
        listOf("changqing", "stellarwave", "qdy", "fish-music").forEach { id ->
            val record = CommunitySourceRegistry.find(id)
                ?: throw AssertionError("$id 未登记")
            assertTrue(record.status.isTerminalBlock, "$id 的历史阻断状态被改成了 ${record.status}")
            val k62 = CommunityAuditCatalog.k62Records.getValue(id)
            assertEquals(K62Outcome.STATIC_BLOCKED, k62.outcome, "$id 重新扫描后仍应判静态阻断")
            assertTrue(k62.staticFindings.isNotEmpty(), "$id 阻断必须列出具体规则")
        }
    }

    @Test
    fun cleanScanDoesNotLiftQuarantineOrHistoricalStatus() {
        val yuningxi = CommunitySourceRegistry.find("yuningxi")!!
        assertEquals(CommunityAuditStatus.QUARANTINED, yuningxi.status, "静态 CLEAN 不得解除隔离")
        assertEquals(
            K62Outcome.STATIC_CLEAN_QUARANTINED,
            CommunityAuditCatalog.k62Records.getValue("yuningxi").outcome,
        )

        val suyin = CommunitySourceRegistry.find("suyin")!!
        assertEquals(
            CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED,
            suyin.status,
            "历史 LX 状态不因本阶段重新扫描而改写",
        )
        assertTrue(
            CommunityAuditCatalog.k62Records.getValue("suyin").note.contains("非真实播放") ||
                CommunityAuditCatalog.k62Records.getValue("suyin").note.contains("不等于真实"),
            "溯音结论必须说明模拟证据不等于真实播放",
        )
    }

    @Test
    fun musicDownloaderV6HasExplicitSourceConclusion() {
        val registry = CommunitySourceRegistry.find("music-downloader-v6")
        assertNotNull(registry, "音乐下载器 V6 必须登记进台账")
        assertEquals(CommunityAuditStatus.BLOCKED, registry.status, "超限且未逐行审计的文件不得标记为可用")

        val record = CommunityAuditCatalog.k62Records.getValue("music-downloader-v6")
        assertEquals(K62Outcome.STATIC_BLOCKED, record.outcome)
        assertEquals(1_822_744, record.obtainedBytes, "应记录实际取得的字节数")
        assertEquals("Apache-2.0", registry.license, "许可证证据必须来自可验证仓库")
        assertTrue(record.sourceRepo.orEmpty().contains("guoyue2010/lxmusic-"))
        assertTrue(record.staticFindings.contains("oversized"), "1.82MB 超过默认 1MB 扫描上限")
        assertNull(record.expectedSha256, "上游没有发布 SHA，不得编造基准")
        assertNull(record.shaMatchesLedger, "无基准时不能声称一致")
    }

    @Test
    fun historicalLxEvidenceIsLabelledAsHistorical() {
        val entry = CommunityAuditCatalog.focusEntries().first { it.candidateId == "suyin" }
        val label = entry.historicalVerification
        assertNotNull(label, "历史 LX 通过必须有说明")
        assertTrue(label.contains("历史"), "必须标明历史证据：$label")
        assertTrue(label.contains("非真实播放") || label.contains("非真实搜索"), "必须排除真实播放误读：$label")
        assertEquals(CommunityAuditStatus.LX_RUNTIME_LOAD_PASSED, entry.status)
    }

    @Test
    fun countsMatchTheActualRecords() {
        assertEquals(8, CommunityAuditCatalog.obtainedCount, "本阶段实际取得 8 个文件")
        assertEquals(6, CommunityAuditCatalog.shaVerifiedCount, "其中 6 个与台账 SHA 一致")
    }
}
