package org.feeluown.mobile.provider.lx

import io.ktor.client.HttpClient
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import org.feeluown.mobile.sourceupdate.ProbeInitializeStatus
import org.feeluown.mobile.sourceupdate.ProbeLoadStatus
import org.feeluown.mobile.sourceupdate.ProbeRuntimeResult
import org.feeluown.mobile.sourceupdate.ProbeSourceIdentity
import org.feeluown.mobile.sourceupdate.ProbeVerdict
import org.feeluown.mobile.sourceupdate.SourceStaticPolicy
import org.feeluown.mobile.sourceupdate.StaticScanReport
import org.feeluown.mobile.sourceupdate.StaticVerdict
import org.feeluown.mobile.sourceupdate.crypto.Sha256

/**
 * 隔离音源兼容性探测器（仅测试代码）。
 *
 * 它回答的问题只有一个：**这个脚本能不能在项目的 LX 运行时里加载、初始化、声明能力**。
 * 它不回答「这个源能不能用」——那需要真实网络，而本探测器刻意不建立任何真实连接：
 * 传入的 [httpClient] 必须是 MockEngine 构建的客户端，所有请求都被测试接管。
 *
 * 三条硬约束：
 * 1. 不改 [org.feeluown.mobile.sourceupdate.CommunitySourceRegistry] 的正式审查结论；
 * 2. 不自动批准任何候选，静态阻断的脚本不进入运行时；
 * 3. 每个候选独立 QuickJS context，finally 里可靠关闭，失败不污染下一个候选。
 *
 * 只存在于 test source set，不会进入生产产物。
 */
internal class QuarantineProbeRunner(
    private val httpClient: HttpClient,
) {

    suspend fun probe(
        candidateId: String,
        sourceName: String,
        sourceText: String,
        expectedSha256: String?,
    ): ProbeRuntimeResult {
        val startedAt = TimeSource.Monotonic.markNow()
        val bytes = sourceText.encodeToByteArray()
        val identity = ProbeSourceIdentity(
            candidateId = candidateId,
            name = sourceName,
            version = declaredVersion(sourceText),
            expectedSha256 = expectedSha256,
            actualSha256 = Sha256.hex(bytes),
            fileSize = bytes.size,
        )

        // 空白名单是有意为之：探测阶段不承认任何域名，这样扫描报告会如实列出脚本想访问的主机。
        val scan = SourceStaticPolicy.scan(sourceText, allowedHosts = emptySet())

        if (bytes.size > LxProtocol.MAX_SCRIPT_BYTES) {
            return blocked(
                identity = identity,
                scan = scan,
                status = ProbeLoadStatus.OVERSIZED,
                verdict = ProbeVerdict.LOAD_FAILED,
                reason = "脚本 ${bytes.size} 字节，超过 ${LxProtocol.MAX_SCRIPT_BYTES} 字节上限",
                elapsed = startedAt,
            )
        }
        if (!identity.shaMatchesExpected) {
            return blocked(
                identity = identity,
                scan = scan,
                status = ProbeLoadStatus.SHA_MISMATCH,
                verdict = ProbeVerdict.LOAD_FAILED,
                reason = "实际 SHA ${identity.actualSha256} 与登记值 ${identity.expectedSha256} 不一致",
                elapsed = startedAt,
            )
        }

        // 先看有没有「不能执行」的静态问题。未声明域名不算：探测阶段本来就还没有声明。
        val intrinsicBlocks = ProbeRuntimeResult(
            sourceIdentity = identity,
            staticVerdict = scan.verdict,
            staticFindings = scan.findings,
            loadStatus = ProbeLoadStatus.STATIC_BLOCKED,
            initializeStatus = ProbeInitializeStatus.NOT_RUN,
        ).intrinsicBlockReasons
        if (intrinsicBlocks.isNotEmpty()) {
            return blocked(
                identity = identity,
                scan = scan,
                status = ProbeLoadStatus.STATIC_BLOCKED,
                verdict = ProbeVerdict.STATIC_BLOCKED,
                reason = intrinsicBlocks.joinToString("; ").take(MAX_ERROR_LENGTH),
                elapsed = startedAt,
            )
        }

        val runtime = LxScriptRuntime(httpClient)
        try {
            runtime.load(
                name = sourceName,
                source = sourceText,
                // deny-all：即便脚本绕过 MockEngine 走到宿主代理，也没有任何域名被放行。
                allowedHosts = emptySet(),
            )
        } catch (error: Exception) {
            return blocked(
                identity = identity,
                scan = scan,
                status = ProbeLoadStatus.LOAD_FAILED,
                verdict = ProbeVerdict.LOAD_FAILED,
                reason = describe(error),
                elapsed = startedAt,
            )
        }

        // 从 initialize 起所有路径都必须关闭 runtime：成功读完成能力后关，异常返回前由 finally 关。
        return try {
            val meta = try {
                runtime.initialize()
            } catch (error: Exception) {
                return blocked(
                    identity = identity,
                    scan = scan,
                    status = ProbeLoadStatus.LOADED,
                    verdict = ProbeVerdict.INITIALIZE_FAILED,
                    reason = describe(error),
                    elapsed = startedAt,
                    initializeStatus = ProbeInitializeStatus.FAILED,
                )
            }
            val hasHandler = runCatching { runtime.hasRequestHandler() }.getOrDefault(false)
            ProbeRuntimeResult(
                sourceIdentity = identity,
                staticVerdict = scan.verdict,
                staticFindings = scan.findings,
                loadStatus = ProbeLoadStatus.LOADED,
                initializeStatus = ProbeInitializeStatus.INITIALIZED,
                declaredPlatforms = meta.platforms.sorted(),
                declaredActions = meta.sources.mapValues { (_, info) -> info.actions },
                declaredQualities = meta.sources.mapValues { (_, info) -> meta.qualitiesOf(info.platform) },
                requestHandlerPresent = hasHandler,
                elapsedMillis = startedAt.elapsedNow().inWholeMilliseconds,
                verdict = if (hasHandler) ProbeVerdict.RUNTIME_COMPATIBLE else ProbeVerdict.PARTIAL,
            )
        } finally {
            runCatching { runtime.close() }
        }
    }

    /** 候选脚本不在本地时的占位结果：如实标记，不编造字节。 */
    fun bytesNotAvailable(
        candidateId: String,
        sourceName: String,
        expectedSha256: String?,
    ): ProbeRuntimeResult = ProbeRuntimeResult(
        sourceIdentity = ProbeSourceIdentity(
            candidateId = candidateId,
            name = sourceName,
            version = null,
            expectedSha256 = expectedSha256,
            actualSha256 = "",
            fileSize = 0,
        ),
        staticVerdict = StaticVerdict.CLEAN,
        staticFindings = emptyList(),
        loadStatus = ProbeLoadStatus.SOURCE_BYTES_NOT_AVAILABLE,
        initializeStatus = ProbeInitializeStatus.NOT_RUN,
        verdict = ProbeVerdict.NOT_RUN,
    )

    private fun blocked(
        identity: ProbeSourceIdentity,
        scan: StaticScanReport,
        status: ProbeLoadStatus,
        verdict: ProbeVerdict,
        reason: String,
        elapsed: TimeMark,
        initializeStatus: ProbeInitializeStatus = ProbeInitializeStatus.NOT_RUN,
    ): ProbeRuntimeResult = ProbeRuntimeResult(
        sourceIdentity = identity,
        staticVerdict = scan.verdict,
        staticFindings = scan.findings,
        loadStatus = status,
        initializeStatus = initializeStatus,
        runtimeError = reason,
        elapsedMillis = elapsed.elapsedNow().inWholeMilliseconds,
        verdict = verdict,
    )

    /**
     * 错误描述截断后返回。
     *
     * 第三方脚本的异常信息里可能带 URL、token 或整段脚本内容，探测器不把它们原样抛给报告。
     */
    private fun describe(error: Exception): String {
        val raw = error.message ?: error::class.simpleName ?: "unknown"
        return raw.take(MAX_ERROR_LENGTH)
    }

    /** 读取脚本头部的 `@version` 注解；没有就返回 null，不猜。 */
    private fun declaredVersion(sourceText: String): String? =
        VERSION_PATTERN.find(sourceText)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val MAX_ERROR_LENGTH = 240
        val VERSION_PATTERN = Regex("""@version\s+([^\s*]+)""")
    }
}
