package org.feeluown.mobile.feature.providercatalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LicensedCatalogAdmissionPolicyTest {
    private fun licensedAEntry(
        upstreamKey: String = "upstream-official-1",
        defaultEnabledCandidate: Boolean = false,
        modernChinesePopCoverageVerified: Boolean = false,
        defaultEnableAuditApproved: Boolean = false,
    ) = LicensedCatalogEntry(
        name = "官方授权音乐库",
        apiDomain = "api.example-official.com",
        operatorName = "Example Official Label",
        upstreamKey = upstreamKey,
        admissionClass = CatalogAdmissionClass.A,
        termsSummary = "CC BY / 官方开放授权，允许应用内在线播放",
        allowedUsages = setOf("online_play", "streaming"),
        onlinePlayPermission = CatalogPermissionStatus.ALLOWED,
        evidenceUrls = listOf("https://example-official.com/terms/license"),
        lastVerifiedAt = "2026-12-24T08:00:00Z",
        modernChinesePopCoverageVerified = modernChinesePopCoverageVerified,
        defaultEnabledCandidate = defaultEnabledCandidate,
        defaultEnableAuditApproved = defaultEnableAuditApproved,
    )

    @Test
    fun aClassRequiresHttpsEvidenceAndAllowedOnlinePlayToBeProductionCandidate() {
        val ok = LicensedCatalogAdmissionPolicy.evaluate(licensedAEntry())
        assertTrue(ok.allowedForProductionCandidate)
        assertFalse(ok.rejected)

        val noEvidence = LicensedCatalogAdmissionPolicy.evaluate(licensedAEntry().copy(evidenceUrls = emptyList()))
        assertFalse(noEvidence.allowedForProductionCandidate)

        val httpOnly = LicensedCatalogAdmissionPolicy.evaluate(
            licensedAEntry().copy(evidenceUrls = listOf("http://example-official.com/terms")),
        )
        assertFalse(httpOnly.allowedForProductionCandidate)

        val conditionalOnline = LicensedCatalogAdmissionPolicy.evaluate(
            licensedAEntry().copy(onlinePlayPermission = CatalogPermissionStatus.CONDITIONAL),
        )
        assertFalse(conditionalOnline.allowedForProductionCandidate)
    }

    @Test
    fun bClassNeverAllowedForProductionOrDefaultEnabledEvenIfRequested() {
        val bEntry = LicensedCatalogEntry(
            name = "公开可访问接口",
            apiDomain = "api.unclear-terms.example.org",
            upstreamKey = "upstream-unclear-1",
            admissionClass = CatalogAdmissionClass.B,
            onlinePlayPermission = CatalogPermissionStatus.UNKNOWN,
            evidenceUrls = listOf("https://api.unclear-terms.example.org/docs"),
            defaultEnabledCandidate = true,
        )
        val decision = LicensedCatalogAdmissionPolicy.evaluate(bEntry)
        assertFalse(decision.allowedForProductionCandidate)
        assertFalse(decision.defaultEnabledAllowed)
        assertFalse(decision.defaultEnabledNowAllowed)
        assertFalse(decision.rejected)
        assertTrue(decision.isolatedTestingOnly)
    }

    @Test
    fun cClassAndRiskSignalsAreRejectedOutright() {
        val cEntry = licensedAEntry().copy(admissionClass = CatalogAdmissionClass.C)
        assertTrue(LicensedCatalogAdmissionPolicy.evaluate(cEntry).rejected)

        val bypassTerms = licensedAEntry().copy(termsSummary = "通过技术手段绕过会员限制播放")
        val bypassDecision = LicensedCatalogAdmissionPolicy.evaluate(bypassTerms)
        assertTrue(bypassDecision.rejected)
        assertFalse(bypassDecision.allowedForProductionCandidate)

        val cardSecretCredential = licensedAEntry().copy(credentialRequirement = "需要购买卡密，来源不明")
        assertTrue(LicensedCatalogAdmissionPolicy.evaluate(cardSecretCredential).rejected)

        val explicitRiskFlag = licensedAEntry().copy(hasBypassOrUnclearCredentialRisk = true)
        assertTrue(LicensedCatalogAdmissionPolicy.evaluate(explicitRiskFlag).rejected)
    }

    @Test
    fun aggregatorMultipleDownstreamRelayUrlsCountAsSingleIndependentUpstream() {
        val upstreamKey = "independent-upstream-alpha"
        val relayLines = listOf(
            LicensedCatalogEntry(
                name = "聚合站线路1",
                apiDomain = "line1.relay.example.com",
                upstreamKey = upstreamKey,
                admissionClass = CatalogAdmissionClass.B,
                isAggregatorRelay = true,
                actualAudioProvider = "底层平台甲",
            ),
            LicensedCatalogEntry(
                name = "聚合站线路2（不同转发 URL）",
                apiDomain = "https://line2.relay.example.com:8443/forward",
                upstreamKey = upstreamKey,
                admissionClass = CatalogAdmissionClass.B,
                isAggregatorRelay = true,
                actualAudioProvider = "底层平台甲",
            ),
            LicensedCatalogEntry(
                name = "聚合站备用入口",
                apiDomain = "backup.relay.example.com",
                upstreamKey = upstreamKey,
                admissionClass = CatalogAdmissionClass.B,
                isAggregatorRelay = true,
            ),
        )
        assertEquals(1, LicensedCatalogAdmissionPolicy.deduplicateIndependentUpstreams(relayLines).size)
        val summary = LicensedCatalogAdmissionPolicy.summarize(relayLines)
        assertEquals(3, summary.totalCount)
        assertEquals(1, summary.independentUpstreamCount)
        assertEquals(3, summary.classBCount)
        assertFalse(summary.catalogGo)
        assertFalse(summary.overallProductGo)
    }

    @Test
    fun differentUpstreamKeysRemainSeparateAndBlankKeysFallBackToDomain() {
        val entries = listOf(
            licensedAEntry(upstreamKey = "up-1").copy(apiDomain = "a.one.com"),
            licensedAEntry(upstreamKey = "up-2").copy(apiDomain = "b.two.com"),
            licensedAEntry(upstreamKey = "").copy(apiDomain = "https://sub.free.example.cn/api"),
            licensedAEntry(upstreamKey = "").copy(apiDomain = "other.free.example.cn/v2"),
        )
        // up-1、up-2 各自独立；后两条无 upstreamKey 但同属 free.example.cn，合并计 1。
        assertEquals(3, LicensedCatalogAdmissionPolicy.summarize(entries).independentUpstreamCount)
    }

    @Test
    fun catalogGoAndOverallProductGoAreFalseWhenModernChinesePopAIsZero() {
        val nonChineseA = licensedAEntry(
            upstreamKey = "up-en-only",
            defaultEnabledCandidate = true,
            modernChinesePopCoverageVerified = false,
        )
        val summary = LicensedCatalogAdmissionPolicy.summarize(listOf(nonChineseA))
        assertEquals(1, summary.defaultEnabledAClassCount)
        assertEquals(0, summary.modernChinesePopAClassCount)
        assertFalse(summary.catalogGo)
        assertFalse(summary.overallProductGo)

        // B 类即便标称现代中文覆盖，也不能贡献 A 类现代中文流行数量。
        val bClaimingCoverage = nonChineseA.copy(
            name = "B 类接口",
            admissionClass = CatalogAdmissionClass.B,
            modernChinesePopCoverageVerified = true,
        )
        val withB = LicensedCatalogAdmissionPolicy.summarize(listOf(nonChineseA, bClaimingCoverage))
        assertEquals(0, withB.modernChinesePopAClassCount)
        assertFalse(withB.catalogGo)
        assertFalse(withB.overallProductGo)
    }

    @Test
    fun modernChinesePopAVerifiedFlipsGoFlagsAndDefaultEnableRequiresAudit() {
        val verifiedA = licensedAEntry(
            upstreamKey = "up-cn-pop",
            defaultEnabledCandidate = true,
            modernChinesePopCoverageVerified = true,
            defaultEnableAuditApproved = false,
        )
        val beforeAudit = LicensedCatalogAdmissionPolicy.evaluate(verifiedA)
        assertTrue(beforeAudit.defaultEnabledAllowed)
        assertTrue(beforeAudit.defaultEnableRequiresAudit)
        assertFalse(beforeAudit.defaultEnabledNowAllowed)

        val summaryBeforeAudit = LicensedCatalogAdmissionPolicy.summarize(listOf(verifiedA))
        assertTrue(summaryBeforeAudit.catalogGo)
        assertTrue(summaryBeforeAudit.overallProductGo)
        assertEquals(1, summaryBeforeAudit.modernChinesePopAClassCount)
        assertEquals(0, summaryBeforeAudit.auditedDefaultEnabledAClassCount)

        val afterAudit = LicensedCatalogAdmissionPolicy.evaluate(
            verifiedA.copy(defaultEnableAuditApproved = true),
        )
        assertTrue(afterAudit.defaultEnabledNowAllowed)
    }
}
