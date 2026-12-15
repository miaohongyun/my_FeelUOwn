package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.2.1 重新审查的语义测试。
 *
 * 重点不是「脚本被 BLOCK 了」这件事，而是**为什么**：
 * 会员绕过和「还没审域名」必须能被分开，否则报告会把两件事混成一句「全部不合格」。
 */
class CommunityStaticReauditTest {

    @Test
    fun k62CleanVerdictsAreAllSuperseded() {
        // K6.2 判 CLEAN 的三个候选，全部在 K6.2.1 被推翻；
        // K6.2.2 进一步区分：前两个有实质风险（阻断），忆音只是没审完（待审查）。
        val expected = mapOf(
            "yuningxi" to K621Outcome.STATIC_BLOCKED,
            "suyin" to K621Outcome.STATIC_BLOCKED,
            "yiyin" to K621Outcome.STATIC_NEEDS_REVIEW,
        )
        expected.forEach { (id, outcome) ->
            val record = CommunityStaticReaudit.recordOf(id)
            assertEquals(outcome, record.outcome, "$id 的 K6.2 CLEAN 结论必须被推翻")
            assertNotNull(record.supersededVerdict, "$id 必须保留 K6.2 原结论以便对照")
            assertTrue(
                record.supersededVerdict!!.contains("CLEAN") || record.supersededVerdict == "SOURCE_OBTAINED_UNVERIFIED",
                "$id 的原结论应记为 CLEAN 系：${record.supersededVerdict}",
            )
        }
    }

    @Test
    fun processGapCandidatesAreNotLabelledAsBlocked() {
        // K6.2.2：仅仅因为「域名没审」「文件没读完」而命中的 BLOCK，不能写成已发现风险。
        listOf("music-downloader-v6", "yiyin").forEach { id ->
            val record = CommunityStaticReaudit.recordOf(id)
            assertEquals(
                K621Outcome.STATIC_NEEDS_REVIEW,
                record.outcome,
                "$id 属于流程缺口，应判待审查而不是阻断",
            )
            assertFalse(record.hasSubstantiveRisk, "$id 没有实质风险命中")
            assertFalse(id in CommunityStaticReaudit.blockedIds(), "$id 不应出现在阻断名单")
        }
    }

    @Test
    fun substantiveRiskCandidatesStayBlocked() {
        assertEquals(
            listOf("changqing", "stellarwave", "qdy", "yuningxi", "suyin", "fish-music"),
            CommunityStaticReaudit.blockedIds(),
            "有实质风险的候选必须维持 STATIC_BLOCKED",
        )
    }

    @Test
    fun everyRecordCarriesReviewVersionAndTimestamp() {
        // 状态变更必须能追溯到「哪一版规则、什么时候」。
        (CommunityStaticReaudit.records.values + CommunityStaticReaudit.missingRecords.values).forEach { record ->
            assertTrue(record.reviewVersion.isNotBlank(), "${record.candidateId} 缺少审查版本")
            assertTrue(record.reviewVersion.startsWith("K6.2"), "审查版本格式不对：${record.reviewVersion}")
            assertTrue(record.reviewedAt.isNotBlank(), "${record.candidateId} 缺少审查时间")
            assertTrue(record.note.isNotBlank(), "${record.candidateId} 缺少审查原因")
        }
    }

    @Test
    fun structuredObfuscationIsDetectedWithoutUnderscoreMarkers() {
        // 玉宁熙那种写法：没有 `_0x`，但有大量 '0x…' 字符串表 + 扁平化 IIFE。
        val table = (0 until 250).joinToString(",") { "'0x${it.toString(16)}'" }
        val script = "(function(n,r){const t=[$table];return t})(1,2)"
        assertEquals(0, Regex("""_0x[0-9a-f]{2,}""").findAll(script).count(), "样本里没有 _0x 标记")

        val findings = K621StaticReviewer.detectStructuredObfuscation(script)
        assertEquals(1, findings.size, "必须识别出字符串表混淆")
        assertEquals("structured-obfuscation", findings.first().ruleId)
        assertEquals(StaticSeverity.BLOCK, findings.first().severity)
        assertTrue(findings.first().evidence.contains("250"), "证据要写明量级：${findings.first().evidence}")
    }

    @Test
    fun normalCodeDoesNotTriggerStructuredObfuscation() {
        val script = """
            const QUALITY = { '128k': { br: 7 }, '320k': { br: 5 } }
            function pick(k) { return QUALITY[k] ?? QUALITY['128k'] }
        """.trimIndent()
        assertTrue(K621StaticReviewer.detectStructuredObfuscation(script).isEmpty(), "正常代码不得误报")
    }

    @Test
    fun hardcodedCredentialIsDetectedAndRedacted() {
        val secret = "abcdef1234567890"
        val script = "const API_KEY = '$secret'\nconst u = 'https://api.example.com'"
        val findings = K621StaticReviewer.detectHardcodedCredentials(script)
        assertEquals(1, findings.size, "必须识别出内嵌凭据")
        assertEquals("hardcoded-credential", findings.first().ruleId)
        assertEquals(StaticSeverity.BLOCK, findings.first().severity)
        assertFalse(findings.first().evidence.contains(secret), "证据里不得出现凭据原文")
        assertTrue(findings.first().evidence.contains("长度 16"), "必须记录长度便于复核：${findings.first().evidence}")
        assertFalse(findings.first().message.contains(secret))
    }

    @Test
    fun redactionNeverLeaksTheValue() {
        val redacted = K621StaticReviewer.redactSecret("'oiapi-0123456789abcdef'")
        assertFalse(redacted.contains("0123456789"), "脱敏后不得含原文片段：$redacted")
        assertTrue(redacted.contains("长度 22"), "必须保留长度信息：$redacted")
    }

    @Test
    fun policyAloneCannotCatchRuntimeReconstructedHosts() {
        // 玉宁熙这条最能说明问题：正式策略判 CLEAN（0 个字面量域名，连 undeclared-host 都没得比），
        // 真正拦住它的是审计层的结构化混淆检测。
        val record = CommunityStaticReaudit.recordOf("yuningxi")
        assertEquals(StaticVerdict.CLEAN, record.policyVerdict, "正式策略确实抓不到这种写法")
        assertTrue(record.policyRules.isEmpty(), "没有字面量域名，也就没有 undeclared-host")
        assertEquals(K621Outcome.STATIC_BLOCKED, record.outcome, "最终仍必须阻断")
        assertTrue(record.auditFindings.any { it.ruleId == "structured-obfuscation" })
        assertTrue(record.whitelistUsed.isEmpty())
    }

    @Test
    fun v6IsOversizedNotMalicious() {
        val record = CommunityStaticReaudit.recordOf("music-downloader-v6")
        assertEquals(setOf(RiskKind.OVERSIZED_UNAUDITED), record.riskKinds, "只应有「未审计」这一项")
        assertFalse(record.hasSubstantiveRisk, "体积超限不是恶意行为的证据")
        assertTrue(record.note.contains("未逐行审计"), "必须写清楚是没看过：${record.note}")
        assertTrue(record.note.contains("不是「发现恶意行为」"), "不得把未审计说成已发现恶意行为")
    }

    @Test
    fun membershipBypassStaysBlockedAndIsLabelled() {
        listOf("changqing", "qdy").forEach { id ->
            val record = CommunityStaticReaudit.recordOf(id)
            assertTrue(
                RiskKind.ACCESS_CONTROL_BYPASS in record.riskKinds,
                "$id 必须保留会员绕过标记",
            )
            assertTrue(record.hasSubstantiveRisk, "$id 属于实质风险")
        }
        assertTrue(RiskKind.CARD_KEY in CommunityStaticReaudit.recordOf("stellarwave").riskKinds)
    }

    @Test
    fun everyObtainedRecordUsesAnEmptyWhitelist() {
        CommunityStaticReaudit.obtainedRecords().forEach { record ->
            assertTrue(record.whitelistUsed.isEmpty(), "${record.candidateId} 记录了非空白名单")
            val expected = if (record.candidateId == "music-downloader-v6") {
                // 超限未逐行审计：域名清单根本建立不起来，不能写成「无独立审查」了事。
                DomainGateVerdict.DYNAMIC_HOST_UNRESOLVED
            } else {
                DomainGateVerdict.NO_INDEPENDENT_REVIEW
            }
            assertEquals(expected, record.domainVerdict, "${record.candidateId} 的域名结论不对")
        }
    }

    @Test
    fun missingCandidatesNeverCarryBytesOrHash() {
        CommunityStaticReaudit.missingRecords.values.forEach { record ->
            assertEquals(K621Outcome.SOURCE_NOT_FOUND, record.outcome)
            assertNull(record.obtainedBytes, "${record.candidateId} 未取得字节却记录了长度")
            assertNull(record.sha256, "${record.candidateId} 未取得字节却记录了 SHA")
            assertTrue(record.whitelistUsed.isEmpty())
            assertEquals(setOf(RiskKind.SOURCE_MISSING), record.riskKinds)
        }
    }

    @Test
    fun recordsCoverExactlyTheThirteenFocusCandidates() {
        val covered = CommunityStaticReaudit.records.keys + CommunityStaticReaudit.missingRecords.keys
        assertEquals(
            CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.toSet(),
            covered,
            "复核记录必须覆盖 13 条，不多不少",
        )
        assertEquals(8, CommunityStaticReaudit.records.size, "取得字节的应为 8 条")
        assertEquals(5, CommunityStaticReaudit.missingRecords.size, "未取得来源的应为 5 条")
    }

    @Test
    fun processGapsAreSeparatedFromSubstantiveRisks() {
        // 「没查完」和「查出来有问题」必须分成两组，否则报告会误导人。
        assertEquals(
            listOf("music-downloader-v6", "yiyin"),
            CommunityStaticReaudit.processGapOnlyIds(),
            "只有 V6（超限未审计）与忆音（域名未审查）属于纯流程缺口",
        )
        assertEquals(
            listOf("changqing", "stellarwave", "qdy", "yuningxi", "suyin", "fish-music"),
            CommunityStaticReaudit.substantiveRiskIds(),
            "实质风险候选清单必须与报告一致",
        )
        assertTrue(
            CommunityStaticReaudit.processGapOnlyIds().none { it in CommunityStaticReaudit.substantiveRiskIds() },
            "两组不得重叠",
        )
    }

    @Test
    fun shaIsNeverSilentlyReplaced() {
        // 8 份字节的 SHA 必须与 K6.2 记录逐字一致：本阶段只重新判定，不换文件。
        CommunityStaticReaudit.obtainedRecords().forEach { record ->
            val k62 = CommunityAuditCatalog.k62Records.getValue(record.candidateId)
            assertEquals(k62.obtainedBytes, record.obtainedBytes, "${record.candidateId} 字节数被改动")
            assertEquals(k62.actualSha256, record.sha256, "${record.candidateId} 的 SHA 被静默替换")
        }
    }

    @Test
    fun reviewerMatchesThePinnedRecordForASyntheticScript() {
        // 用一个不依赖第三方字节的样本，验证「复核器算出来的」和「台账写死的」是同一条规则。
        val script = "const API_KEY = 'abcdef1234567890'\nconst u = 'https://api.example.com/x'"
        val review = K621StaticReviewer.review("yiyin", script)
        assertEquals(K621Outcome.STATIC_BLOCKED, review.outcome)
        assertTrue(review.policyRules.contains("undeclared-host"))
        assertEquals(listOf("hardcoded-credential"), review.auditFindings.map { it.ruleId })
        assertTrue(review.riskKinds.contains(RiskKind.UNREVIEWED_DOMAIN))
        assertTrue(review.riskKinds.contains(RiskKind.HARDCODED_CREDENTIAL))
    }

    @Test
    fun reviewOfMissingBytesIsSourceNotFoundNotClean() {
        val review = K621StaticReviewer.review("nianxin", null)
        assertEquals(K621Outcome.SOURCE_NOT_FOUND, review.outcome)
        assertEquals(setOf(RiskKind.SOURCE_MISSING), review.riskKinds)
        assertNull(review.policyVerdict, "没有字节就不该有策略结论")
    }
}
