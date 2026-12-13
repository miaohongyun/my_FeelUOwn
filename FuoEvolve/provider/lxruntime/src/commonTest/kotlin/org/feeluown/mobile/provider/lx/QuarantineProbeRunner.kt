package org.feeluown.mobile.provider.lx

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import org.feeluown.mobile.sourceupdate.SourceStaticPolicy
import org.feeluown.mobile.sourceupdate.StaticScanReport
import org.feeluown.mobile.sourceupdate.crypto.Sha256

/**
 * 探测器需要的最小运行时能力。
 *
 * 抽出这个窄接口**只为在测试里注入取消与失败**：没有它就无法证明「取消会向上传播」，
 * 因为 [LxScriptRuntime] 是 final class 且行为由真实 QuickJS 决定。
 * 生产运行时一行未改，接口也只存在于测试 source set。
 */
internal interface ProbeRuntime {
    suspend fun load(name: String, source: String, allowedHosts: Set<String>)
    suspend fun initialize(): LxScriptMeta
    suspend fun hasRequestHandler(): Boolean
    suspend fun close()
}

/** 把真实 [LxScriptRuntime] 适配成 [ProbeRuntime]。 */
internal class LxProbeRuntime(private val runtime: LxScriptRuntime) : ProbeRuntime {
    override suspend fun load(name: String, source: String, allowedHosts: Set<String>) =
        runtime.load(name = name, source = source, allowedHosts = allowedHosts)

    override suspend fun initialize(): LxScriptMeta = runtime.initialize()

    override suspend fun hasRequestHandler(): Boolean = runtime.hasRequestHandler()

    override suspend fun close() = runtime.close()
}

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
    private val runtimeFactory: (HttpClient) -> ProbeRuntime = { LxProbeRuntime(LxScriptRuntime(it)) },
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
        // 走到这里说明扫描**真的执行了**，才允许把结论映射成 CLEAN/NEEDS_REVIEW/BLOCKED。
        val staticStatus = ProbeStaticStatus.of(scan.verdict)

        if (bytes.size > LxProtocol.MAX_SCRIPT_BYTES) {
            return blocked(
                identity = identity,
                scan = scan,
                staticStatus = staticStatus,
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
                staticStatus = staticStatus,
                status = ProbeLoadStatus.SHA_MISMATCH,
                verdict = ProbeVerdict.LOAD_FAILED,
                reason = "实际 SHA ${identity.actualSha256} 与登记值 ${identity.expectedSha256} 不一致",
                elapsed = startedAt,
            )
        }

        // 先看有没有「不能执行」的静态问题。未声明域名不算：探测阶段本来就还没有声明。
        val intrinsicBlocks = intrinsicBlockReasonsOf(scan.findings)
        if (intrinsicBlocks.isNotEmpty()) {
            return blocked(
                identity = identity,
                scan = scan,
                staticStatus = staticStatus,
                status = ProbeLoadStatus.STATIC_BLOCKED,
                verdict = ProbeVerdict.STATIC_BLOCKED,
                reason = intrinsicBlocks.joinToString("; "),
                elapsed = startedAt,
            )
        }

        val runtime = runtimeFactory(httpClient)
        // 从 runtime 建好那一刻起，所有路径都必须关闭它：load 失败、初始化失败、以及取消，
        // 全部由下面这个 finally 兜住，不会留下没关的 QuickJS context。
        return try {
            try {
                runtime.load(sourceName, sourceText, emptySet())
            } catch (cancelled: CancellationException) {
                // 取消不是「加载失败」。原样重抛，否则用户取消会被记成 LOAD_FAILED。
                throw cancelled
            } catch (error: Exception) {
                return blocked(
                    identity = identity,
                    scan = scan,
                    staticStatus = staticStatus,
                    status = ProbeLoadStatus.LOAD_FAILED,
                    verdict = ProbeVerdict.LOAD_FAILED,
                    reason = ProbeErrorSummary.describe(error),
                    elapsed = startedAt,
                )
            }

            val meta = try {
                runtime.initialize()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return blocked(
                    identity = identity,
                    scan = scan,
                    staticStatus = staticStatus,
                    status = ProbeLoadStatus.LOADED,
                    verdict = ProbeVerdict.INITIALIZE_FAILED,
                    reason = ProbeErrorSummary.describe(error),
                    elapsed = startedAt,
                    initializeStatus = ProbeInitializeStatus.FAILED,
                )
            }
            val hasHandler = try {
                runtime.hasRequestHandler()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // 只有这里可以把普通异常降级成 false：读不到处理器等同于「没声明」，
                // 属于 PARTIAL 而不是失败。取消仍然在上面被重抛，不受此影响。
                false
            }
            ProbeRuntimeResult(
                sourceIdentity = identity,
                staticStatus = staticStatus,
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
            // 清理必须发生，即使当前协程已被取消：NonCancellable 保证 close 真的跑完，
            // 而不是被取消检查直接打断、留下一个没关的 QuickJS context。
            withContext(NonCancellable) {
                try {
                    runtime.close()
                } catch (cancelled: CancellationException) {
                    // 清理阶段自身抛取消仍然传播，不在这里吞掉。
                    throw cancelled
                } catch (closeError: Exception) {
                    // 关闭失败不能覆盖探测结果——这是唯一一处有意吞掉普通异常，
                    // 且只影响清理，不影响任何状态判定。
                }
            }
        }
    }

    /**
     * 候选脚本不在本地时的占位结果：如实标记，不编造字节。
     *
     * 关键点：没有字节就**没有执行静态扫描**，所以静态状态必须是
     * [ProbeStaticStatus.NOT_RUN]，不能是 `CLEAN`。「没查」不等于「查过没问题」。
     */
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
        staticStatus = ProbeStaticStatus.NOT_RUN,
        staticFindings = emptyList(),
        loadStatus = ProbeLoadStatus.SOURCE_BYTES_NOT_AVAILABLE,
        initializeStatus = ProbeInitializeStatus.NOT_RUN,
        verdict = ProbeVerdict.NOT_RUN,
    )

    private fun blocked(
        identity: ProbeSourceIdentity,
        scan: StaticScanReport,
        staticStatus: ProbeStaticStatus,
        status: ProbeLoadStatus,
        verdict: ProbeVerdict,
        reason: String,
        elapsed: TimeMark,
        initializeStatus: ProbeInitializeStatus = ProbeInitializeStatus.NOT_RUN,
    ): ProbeRuntimeResult = ProbeRuntimeResult(
        sourceIdentity = identity,
        staticStatus = staticStatus,
        staticFindings = scan.findings,
        loadStatus = status,
        initializeStatus = initializeStatus,
        runtimeError = reason,
        elapsedMillis = elapsed.elapsedNow().inWholeMilliseconds,
        verdict = verdict,
    )

    /** 读取脚本头部的 `@version` 注解；没有就返回 null，不猜。 */
    private fun declaredVersion(sourceText: String): String? =
        VERSION_PATTERN.find(sourceText)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        val VERSION_PATTERN = Regex("""@version\s+([^\s*]+)""")
    }
}
