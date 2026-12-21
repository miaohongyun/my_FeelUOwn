package org.feeluown.mobile

import platform.Foundation.NSData

interface IosMediaLibraryOutput {
    fun hasPermission(): Boolean
    fun requestPermission(completionHandler: (Boolean) -> Unit)
    fun tracksJson(): String

    /**
     * K6.14 本地音质检查钩子。MPMediaItem 的 ipod-library:// 地址不可由 App 直接读取，
     * 因此原生侧只对可访问的 file:// 曲目返回头部字节；默认返回 null 表示未知。
     */
    fun readAudioHeader(localUri: String?, maxBytes: Long): NSData? = null

    /** 对可访问文件流式计算 SHA-256；默认返回 null 表示未计算。 */
    fun audioSha256(localUri: String?): String? = null

    /** 对可访问文件返回真实字节数；默认返回 null 表示未知。 */
    fun audioFileSize(localUri: String?): Long? = null
}
