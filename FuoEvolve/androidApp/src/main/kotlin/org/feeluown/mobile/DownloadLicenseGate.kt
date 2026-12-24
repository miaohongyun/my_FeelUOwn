package org.feeluown.mobile

/**
 * K6.22-E 严格逐曲下载许可门禁。
 *
 * 在统一权威判断 [evaluateDownloadPermission] 的基础上补齐证据完整性校验（不修改 core:model）：
 * - [evaluateDownloadPermission] 已通过（含非 DENIED、个人复制许可、平台下载许可、状态与 NC 署名条件）；
 * - 许可类型明确（非 UNKNOWN / 空白）；
 * - [TrackLicense.downloadPermissionEvidence] 证据说明非空白。
 *
 * 任何 UNKNOWN、仅在线可播（playLicense=true 但下载字段未放行）、需要绕过登录/会员限制、
 * 来源明确禁止下载或缺少许可证据说明的曲目一律拒绝。
 */
fun evaluateStrictDownloadPermission(track: MusicTrack): DownloadPermissionDecision {
    val base = evaluateDownloadPermission(track)
    if (!base.allowed) return base
    val license = track.license
        ?: return DownloadPermissionDecision(
            false, DownloadPermissionStatus.UNKNOWN, "该曲目未提供下载许可，暂不支持下载",
        )
    if (!license.isKnown) {
        return DownloadPermissionDecision(
            false, DownloadPermissionStatus.UNKNOWN, "该曲目许可类型未核实，暂不支持下载",
        )
    }
    if (license.downloadPermissionEvidence.isNullOrBlank()) {
        return DownloadPermissionDecision(
            false, license.downloadPermissionStatus, "该曲目缺少下载许可证据说明，暂不支持下载",
        )
    }
    return base
}

/** 严格门禁的布尔便捷形式：只有许可明确且证据齐全才返回 true。 */
fun isStrictDownloadAllowed(track: MusicTrack): Boolean =
    evaluateStrictDownloadPermission(track).allowed
