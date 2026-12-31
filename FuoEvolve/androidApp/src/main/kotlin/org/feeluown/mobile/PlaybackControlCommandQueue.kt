package org.feeluown.mobile

/**
 * K6.29-A4：待发送播放控制命令的合并/去重纯函数（与 Android Bundle/Looper 解耦，便于 JVM 单测）。
 *
 * 规则：
 * - 新 PLAY 入队时清除队列中旧的 PLAY/PAUSE/STOP/RESUME，防止旧暂停把新点播的歌停掉；
 * - 其余命令按 action 合并，只保留最新一条参数（循环模式、窗口更新等后发覆盖先发）；
 * - 队列总长度上限 [MAX_PENDING_COMMANDS]，超出时丢弃最旧项。
 */
internal object PlaybackControlCommandQueue {
    const val MAX_PENDING_COMMANDS = 8

    fun <A> merge(
        pending: List<Pair<String, A>>,
        action: String,
        args: A,
        playAction: String,
        pauseAction: String,
        stopAction: String,
        resumeAction: String,
    ): List<Pair<String, A>> {
        val result = ArrayList(pending)
        if (action == playAction) {
            result.removeAll { (oldAction, _) ->
                oldAction == playAction || oldAction == pauseAction ||
                    oldAction == stopAction || oldAction == resumeAction
            }
        } else {
            result.removeAll { (oldAction, _) -> oldAction == action }
        }
        result.add(action to args)
        while (result.size > MAX_PENDING_COMMANDS) {
            result.removeAt(0)
        }
        return result
    }
}
