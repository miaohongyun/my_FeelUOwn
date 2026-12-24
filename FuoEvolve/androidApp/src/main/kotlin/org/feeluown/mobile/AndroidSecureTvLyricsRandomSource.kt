package org.feeluown.mobile

import java.security.SecureRandom

/**
 * Android 侧的安全随机字节源。
 *
 * 电视歌词会话的 sessionId、一次性授权凭据与接收端凭据都必须来自平台安全随机源；
 * 生产环境禁止回退到 `kotlin.random.Random.Default` 等可预测伪随机实现。
 */
internal class AndroidSecureTvLyricsRandomSource : TvLyricsRandomSource {
    private val secureRandom = SecureRandom()

    override fun nextBytes(bytes: ByteArray) {
        secureRandom.nextBytes(bytes)
    }
}
