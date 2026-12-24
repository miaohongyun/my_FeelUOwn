package org.feeluown.mobile

/**
 * K6.22-D：可选的单条播放历史删除能力。
 *
 * 以独立接口提供，避免破坏既有 [ListeningHistoryRepository] 测试替身与第三方实现；
 * 生产实现（SQLDelight 历史仓储与历史适配装饰器）实现本接口后，UI 可通过 [deleteListeningSession] 调用。
 */
interface ListeningHistorySessionDeleter {
    /** 删除指定会话的历史事件及其关联关系；会话不存在时视为成功幂等返回。 */
    suspend fun deleteSession(sessionKey: String)
}

/** 若仓储支持单条删除则执行并返回 true，否则返回 false 供 UI 明确提示不支持。 */
suspend fun ListeningHistoryRepository.deleteListeningSession(sessionKey: String): Boolean {
    val deleter = this as? ListeningHistorySessionDeleter ?: return false
    deleter.deleteSession(sessionKey)
    return true
}
