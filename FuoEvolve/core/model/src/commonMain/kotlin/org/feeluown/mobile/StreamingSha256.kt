package org.feeluown.mobile

/**
 * 可增量进度的 SHA-256。
 *
 * 本地曲库扫描不能把整首歌曲一次性读进内存，因此把摘要计算拆成 update/finish。
 * 该实现只依赖 Kotlin 标准库，可在 Android、iOS、Desktop 的 common 代码中共用。
 */
class StreamingSha256 {
    private val state = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
    )
    private val block = ByteArray(BLOCK_SIZE)
    private val w = IntArray(64)
    private var blockLength = 0
    private var byteCount = 0L

    /** 追加一段字节；offset/length 必须在数组范围内。 */
    fun update(input: ByteArray, offset: Int = 0, length: Int = input.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= input.size) {
            "SHA-256 update range out of bounds"
        }
        if (length == 0) return
        byteCount += length.toLong()
        var consumed = 0
        if (blockLength > 0) {
            val take = minOf(BLOCK_SIZE - blockLength, length)
            input.copyInto(block, destinationOffset = blockLength, startIndex = offset, endIndex = offset + take)
            blockLength += take
            consumed += take
            if (blockLength == BLOCK_SIZE) {
                compress(block, 0)
                blockLength = 0
            }
        }
        while (consumed + BLOCK_SIZE <= length) {
            compress(input, offset + consumed)
            consumed += BLOCK_SIZE
        }
        if (consumed < length) {
            input.copyInto(block, destinationOffset = 0, startIndex = offset + consumed, endIndex = offset + length)
            blockLength = length - consumed
        }
    }

    /** 结束摘要并返回 64 位小写十六进制字符串。 */
    fun finishHex(): String {
        val bitLength = byteCount * 8L
        block[blockLength] = 0x80.toByte()
        blockLength++
        if (blockLength > 56) {
            while (blockLength < BLOCK_SIZE) {
                block[blockLength] = 0
                blockLength++
            }
            compress(block, 0)
            blockLength = 0
        }
        while (blockLength < 56) {
            block[blockLength] = 0
            blockLength++
        }
        for (index in 0 until 8) {
            block[56 + index] = (bitLength ushr (56 - index * 8)).toByte()
        }
        compress(block, 0)
        return buildString(64) {
            state.forEach { value ->
                repeat(8) { shift ->
                    val nibble = (value ushr (28 - shift * 4)) and 0x0F
                    append(HEX[nibble])
                }
            }
        }
    }

    private fun compress(input: ByteArray, blockOffset: Int) {
        for (index in 0 until 16) {
            val base = blockOffset + index * 4
            w[index] = ((input[base].toInt() and 0xFF) shl 24) or
                ((input[base + 1].toInt() and 0xFF) shl 16) or
                ((input[base + 2].toInt() and 0xFF) shl 8) or
                (input[base + 3].toInt() and 0xFF)
        }
        for (index in 16 until 64) {
            val s0 = rotateRight(w[index - 15], 7) xor rotateRight(w[index - 15], 18) xor (w[index - 15] ushr 3)
            val s1 = rotateRight(w[index - 2], 17) xor rotateRight(w[index - 2], 19) xor (w[index - 2] ushr 10)
            w[index] = w[index - 16] + s0 + w[index - 7] + s1
        }
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (index in 0 until 64) {
            val s1 = rotateRight(e, 6) xor rotateRight(e, 11) xor rotateRight(e, 25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + K[index] + w[index]
            val s0 = rotateRight(a, 2) xor rotateRight(a, 13) xor rotateRight(a, 22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
        state[4] += e
        state[5] += f
        state[6] += g
        state[7] += h
    }

    private companion object {
        const val BLOCK_SIZE = 64
        const val HEX = "0123456789abcdef"
        val K = intArrayOf(
            0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
            0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
            0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
            0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
            0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
            0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
            0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
            0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
            0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
            0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
            0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
            0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
        )

        fun rotateRight(value: Int, bits: Int): Int = (value ushr bits) or (value shl (32 - bits))
    }
}
