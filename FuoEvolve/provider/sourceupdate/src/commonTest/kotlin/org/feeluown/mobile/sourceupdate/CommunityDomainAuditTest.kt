package org.feeluown.mobile.sourceupdate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.2.1 域名独立审查的语义测试。
 *
 * 核心要证明的一件事：**脚本自己声明的域名不能变成白名单**。
 * 只要这条成立，`undeclared-host` 才有意义。
 */
class CommunityDomainAuditTest {

    private val scriptWithHost = """
        const API = 'https://api.example.com/search'
        function search(kw) { return lx.request(API + '?q=' + kw) }
    """.trimIndent()

    @Test
    fun scriptDeclaredHostsNeverBecomeWhitelist() {
        // 静态提取当然能看见这个域名……
        assertTrue("api.example.com" in SourceStaticPolicy.extractHosts(scriptWithHost))

        // ……但它不是白名单。K6.2 的错误就是把这两件事当成了一件。
        assertTrue(
            CommunityDomainAudit.whitelistFor("yiyin").isEmpty(),
            "未完成独立审查的候选，白名单必须为空",
        )

        val scan = SourceStaticPolicy.scan(
            scriptWithHost,
            allowedHosts = CommunityDomainAudit.whitelistFor("yiyin"),
        )
        assertEquals(StaticVerdict.BLOCKED, scan.verdict, "未审查域名必须命中 BLOCK")
        assertTrue(
            scan.findings.any { it.ruleId == "undeclared-host" },
            "必须命中 undeclared-host，实际：${scan.findings.map { it.ruleId }}",
        )
    }

    @Test
    fun selfDeclaredHostsAreNotAcceptedEvenWhenTheyLookOfficial() {
        val script = """const u = 'https://music.163.com/api/search'"""
        val scan = SourceStaticPolicy.scan(script, allowedHosts = CommunityDomainAudit.whitelistFor("qdy"))
        assertEquals(StaticVerdict.BLOCKED, scan.verdict, "看起来像官方域名也必须先审查")
        assertTrue(scan.findings.any { it.ruleId == "undeclared-host" })
    }

    @Test
    fun whitelistIsEmptyForAllThirteenCandidates() {
        CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.forEach { id ->
            assertTrue(
                CommunityDomainAudit.whitelistFor(id).isEmpty(),
                "$id 的白名单不为空：本阶段没有任何候选完成独立审查",
            )
        }
        assertEquals(
            CommunityAuditCatalog.FOCUS_CANDIDATE_IDS,
            CommunityDomainAudit.pendingReviewIds(),
            "13 条全部处于待审查状态",
        )
        assertTrue(CommunityDomainAudit.reviewedIds().isEmpty(), "不得有候选被标记为已审查")
    }

    @Test
    fun everyFocusCandidateHasItsOwnDomainInventory() {
        val focus = CommunityAuditCatalog.FOCUS_CANDIDATE_IDS.toSet()
        assertEquals(focus, CommunityDomainAudit.audits.keys, "域名目录必须与 13 条一一对应")
        CommunityDomainAudit.audits.values.forEach { audit ->
            assertEquals(audit.candidateId.trim(), audit.candidateId, "candidateId 不得含首尾空白")
            // 要么有清单，要么明确写了「为什么没有清单」——不许两者皆无。
            assertTrue(
                audit.hosts.isNotEmpty() || audit.dynamicHostNote != null,
                "${audit.candidateId} 既没有域名清单也没有不可枚举说明",
            )
            // 清单里的域名必须是裸主机名，不能带 scheme 或端口，否则白名单匹配会失效。
            audit.hosts.forEach { host ->
                assertTrue(
                    "://" !in host.host && ":" !in host.host,
                    "${audit.candidateId} 的域名 ${host.host} 不是裸主机名",
                )
                assertEquals(host.host.lowercase(), host.host, "域名必须小写：${host.host}")
            }
        }
    }

    @Test
    fun obfuscatedCandidateExplainsWhyHostsCannotBeEnumerated() {
        val yuningxi = CommunityDomainAudit.auditOf("yuningxi")
        assertTrue(yuningxi.hosts.isEmpty(), "混淆脚本不应有可信的字面量域名清单")
        val note = assertNotNull(yuningxi.dynamicHostNote, "取不到域名必须写明原因")
        assertTrue(note.contains("混淆"), "必须说明是混淆导致取不到：$note")
    }

    @Test
    fun dynamicConcatenatedHostIsNotTreatedAsSafe() {
        val script = """
            const host = 'https://' + ['api', 'example', 'com'].join('.')
            lx.request(host + '/search')
        """.trimIndent()
        val signals = CommunityDomainGate.dynamicSignals(script, SourceStaticPolicy.extractHosts(script))
        assertTrue("url-concat" in signals, "字符串拼接构造域名必须被识别：$signals")

        val gate = CommunityDomainGate.evaluate("yiyin", script)
        assertTrue(
            gate.verdict != DomainGateVerdict.REVIEWED_CLEAN,
            "动态拼接域名不得被判为已审查干净",
        )
    }

    @Test
    fun noLiteralHostButNetworkCallsIsFlagged() {
        val script = """
            const u = buildUrl()
            lx.request(u, {}, (err, resp) => {})
        """.trimIndent()
        assertEquals(
            emptySet(),
            SourceStaticPolicy.extractHosts(script),
            "这段脚本确实没有字面量域名",
        )
        val signals = CommunityDomainGate.dynamicSignals(script, emptySet())
        assertTrue(
            "no-literal-host-with-network-calls" in signals,
            "有网络调用却提取不到域名，必须当成动态域名：$signals",
        )
    }

    @Test
    fun plainScriptWithoutNetworkIsNotFlaggedAsDynamic() {
        val script = "const answer = 1 + 1; send(EVENT_NAMES.inited, { sources: {} })"
        assertTrue(CommunityDomainGate.dynamicSignals(script, emptySet()).isEmpty(), "无网络调用不得误报")
    }

    @Test
    fun missingBytesYieldNotRunInsteadOfClean() {
        val gate = CommunityDomainGate.evaluate("nianxin", null)
        assertEquals(DomainGateVerdict.NOT_RUN, gate.verdict, "没有字节只能是 NOT_RUN，不能是 CLEAN")
        assertTrue(gate.whitelistUsed.isEmpty())
    }

    @Test
    fun oversizedScriptHasNoTrustworthyInventory() {
        val huge = "a".repeat(SourceStaticPolicy.DEFAULT_MAX_SCRIPT_BYTES + 1)
        val gate = CommunityDomainGate.evaluate("music-downloader-v6", huge)
        assertEquals(DomainGateVerdict.DYNAMIC_HOST_UNRESOLVED, gate.verdict)
        assertTrue(gate.dynamicSignals.contains("oversized-unscanned"))
        assertTrue(gate.unreviewedHosts.isEmpty(), "未逐行审计时不得输出碎片化的域名清单")
    }

    @Test
    fun reviewedWhitelistActuallyOpensTheGate() {
        // 机制必须能打开，否则「全 BLOCK」就只是把开关焊死了。
        val reviewed = CandidateDomainAudit(
            candidateId = "synthetic",
            state = DomainReviewState.REVIEWED,
            hosts = listOf(
                ReviewedHost("api.example.com", "搜索 API", "人工核对上游文档", HostDecision.ALLOW),
            ),
        )
        assertEquals(setOf("api.example.com"), reviewed.allowedHosts)

        val scan = SourceStaticPolicy.scan(scriptWithHost, allowedHosts = reviewed.allowedHosts)
        assertEquals(StaticVerdict.CLEAN, scan.verdict, "已审查放行的域名不应再命中 undeclared-host")
    }

    @Test
    fun pendingOrDeniedHostsNeverEnterWhitelist() {
        val pending = CandidateDomainAudit(
            candidateId = "synthetic",
            state = DomainReviewState.PENDING_REVIEW,
            hosts = listOf(ReviewedHost("a.com", "api", "e", HostDecision.ALLOW)),
        )
        assertTrue(pending.allowedHosts.isEmpty(), "PENDING_REVIEW 状态下的 ALLOW 不算数")

        val reviewedDeny = CandidateDomainAudit(
            candidateId = "synthetic",
            state = DomainReviewState.REVIEWED,
            hosts = listOf(ReviewedHost("a.com", "api", "e", HostDecision.DENY)),
        )
        assertTrue(reviewedDeny.allowedHosts.isEmpty(), "DENY 不得进白名单")
        assertEquals(listOf("a.com"), reviewedDeny.deniedHosts)
    }

    @Test
    fun unknownCandidateIsNeverReviewed() {
        val audit = CommunityDomainAudit.auditOf("never-registered")
        assertEquals(DomainReviewState.NOT_REVIEWED, audit.state)
        assertTrue(audit.allowedHosts.isEmpty())
        assertNull(audit.reviewedAt)
        assertNotNull(audit.dynamicHostNote, "未登记也必须说明为什么没有清单")
    }
}
