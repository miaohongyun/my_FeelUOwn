package org.feeluown.mobile.provider.lx

import org.feeluown.mobile.sourceupdate.StaticFinding
import org.feeluown.mobile.sourceupdate.StaticSeverity
import org.feeluown.mobile.sourceupdate.StaticVerdict

/**
 * 隔离探测的结果模型（**仅测试代码**）。
 *
 * K6.1.1 起从 `provider:sourceupdate` 的 commonMain 移到这里：这些类型只服务于隔离探测，
 * 没有任何生产代码引用，留在 commonMain 会随正式产物一起发布。移入 `commonTest` 后
 * 它不出现在任何 target 的正式 klib / jar / aar 里。
 *
 * 刻意不合并成一个 Boolean：静态阻断、加载失败、初始化失败、兼容通过是四种不同的事，
 * 用一个布尔会把「跑不起来」和「跑起来了但没声明能力」混成同一个答案。
 */

/** 脚本身份：字节层面的证据，用于和台账里的登记值逐项核对。 */
data class ProbeSourceIdentity(
    val candidateId: String,
    val name: String,
    val version: String?,
    val expectedSha256: String?,
    val actualSha256: String,
    val fileSize: Int,
) {
    /** 台账没有登记 SHA 时不算失配，只算「无法核对」。 */
    val shaMatchesExpected: Boolean
        get() = expectedSha256.isNullOrBlank() || expectedSha256.equals(actualSha256, ignoreCase = true)
}

/**
 * 静态扫描在探测侧的状态。
 *
 * 与生产侧的 [StaticVerdict] 分开，是因为这里多了一个生产里不存在的状态：[NOT_RUN]。
 * 没有脚本字节就没有执行过扫描，此时**不能**声称 `CLEAN`——「没查」和「查过没问题」
 * 是两件事，混在一起会让报告撒谎。
 */
enum class ProbeStaticStatus {
    /** 没有脚本字节，静态扫描从未执行。绝不等于「扫描通过」。 */
    NOT_RUN,
    CLEAN,
    NEEDS_REVIEW,
    BLOCKED,
    ;

    companion object {
        /**
         * 把生产侧的扫描结论映射成探测侧状态。
         *
         * 只有真的调用过 [org.feeluown.mobile.sourceupdate.SourceStaticPolicy.scan] 才会有
         * 这个调用；没有扫描结果时不要调用它，直接用 [NOT_RUN]。
         */
        fun of(verdict: StaticVerdict): ProbeStaticStatus = when (verdict) {
            StaticVerdict.CLEAN -> CLEAN
            StaticVerdict.NEEDS_REVIEW -> NEEDS_REVIEW
            StaticVerdict.BLOCKED -> BLOCKED
        }
    }
}

/** 加载阶段的状态。与 [ProbeVerdict] 分开，避免把「没跑」和「跑失败」压成同一个值。 */
enum class ProbeLoadStatus {
    LOADED,

    /** 候选脚本字节不在本地，无法探测。绝不伪造内容。 */
    SOURCE_BYTES_NOT_AVAILABLE,
    OVERSIZED,
    SHA_MISMATCH,
    STATIC_BLOCKED,
    LOAD_FAILED,
    NOT_RUN,
}

enum class ProbeInitializeStatus {
    INITIALIZED,
    FAILED,
    NOT_RUN,
}

/**
 * 最终判定。
 *
 * [RUNTIME_COMPATIBLE] 只表示「脚本能在隔离运行时里加载、初始化、并声明了 request 处理器」，
 * 不代表任何平台可用性，更不代表真实播放通过。
 */
enum class ProbeVerdict {
    STATIC_BLOCKED,
    LOAD_FAILED,
    INITIALIZE_FAILED,
    RUNTIME_COMPATIBLE,
    PARTIAL,
    NOT_RUN,
}

/** 一次隔离探测的完整结果。 */
data class ProbeRuntimeResult(
    val sourceIdentity: ProbeSourceIdentity,
    /** 静态扫描状态。默认 [ProbeStaticStatus.NOT_RUN]，因为没有扫描就不能声称扫过。 */
    val staticStatus: ProbeStaticStatus = ProbeStaticStatus.NOT_RUN,
    val staticFindings: List<StaticFinding> = emptyList(),
    val loadStatus: ProbeLoadStatus = ProbeLoadStatus.NOT_RUN,
    val initializeStatus: ProbeInitializeStatus = ProbeInitializeStatus.NOT_RUN,
    val declaredPlatforms: List<String> = emptyList(),
    val declaredActions: Map<String, List<String>> = emptyMap(),
    val declaredQualities: Map<String, List<String>> = emptyMap(),
    val requestHandlerPresent: Boolean = false,
    val runtimeError: String? = null,
    val elapsedMillis: Long = 0,
    val verdict: ProbeVerdict = ProbeVerdict.NOT_RUN,
) {
    /** 静态扫描是否真的执行过。报告据此区分「未扫描」与「扫描通过」。 */
    val staticScanPerformed: Boolean get() = staticStatus != ProbeStaticStatus.NOT_RUN

    /** 真正阻断运行的静态问题，见 [intrinsicBlockReasonsOf]。 */
    val intrinsicBlockReasons: List<String> get() = intrinsicBlockReasonsOf(staticFindings)

    companion object {
        const val UNDECLARED_HOST_RULE = "undeclared-host"
    }
}

/**
 * 真正阻断运行的静态问题。
 *
 * `undeclared-host` 被单独排除：探测阶段还没有「声明」，脚本里出现任何域名都必然被判未声明。
 * 它是「需要登记」，不是「不能执行」——探测本身走 MockEngine，一个真实请求都发不出去。
 * 这条区分只影响是否继续做兼容性探测，不改变静态扫描的原始结论。
 */
internal fun intrinsicBlockReasonsOf(findings: List<StaticFinding>): List<String> =
    findings
        .filter { it.severity == StaticSeverity.BLOCK && it.ruleId != ProbeRuntimeResult.UNDECLARED_HOST_RULE }
        .map { "${it.ruleId}: ${it.message}" }

/**
 * 一次被拦截的网络请求。
 *
 * 探测阶段所有请求都由 MockEngine 接管，所以这里记录的是「脚本想请求什么」，
 * 而不是「真实平台返回了什么」。两者不能混为一谈。
 */
data class ProbeNetworkResult(
    val requestHost: String,
    val requestPath: String,
    val requestMethod: String,
    val mockResponseStatus: Int,
    val intercepted: Boolean,
    val deniedReason: String? = null,
)

/** 动态拼接域名、静态无法确认时的标记，不因此扩大生产白名单。 */
const val DYNAMIC_HOST_UNRESOLVED = "DYNAMIC_HOST_UNRESOLVED"
