package com.nexustools.jitdynamo.plugin

/**
 * Pure-Kotlin FIPS 180-4 SHA-256 implementation with zero platform dependencies.
 */
object DynamoPluginSha256 {
    private val INITIAL_STATE = intArrayOf(
        0x6a09e667.toInt(),
        0xbb67ae85.toInt(),
        0x3c6ef372.toInt(),
        0xa54ff53a.toInt(),
        0x510e527f.toInt(),
        0x9b05688c.toInt(),
        0x1f83d9ab.toInt(),
        0x5be0cd19.toInt()
    )

    private val ROUND_CONSTANTS = intArrayOf(
        0x428a2f98.toInt(), 0x71374491.toInt(), 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b.toInt(), 0x59f111f1.toInt(), 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01.toInt(), 0x243185be.toInt(), 0x550c7dc3.toInt(),
        0x72be5d74.toInt(), 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6.toInt(), 0x240ca1cc.toInt(),
        0x2de92c6f.toInt(), 0x4a7484aa.toInt(), 0x5cb0a9dc.toInt(), 0x76f988da.toInt(),
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351.toInt(), 0x14292967.toInt(),
        0x27b70a85.toInt(), 0x2e1b2138.toInt(), 0x4d2c6dfc.toInt(), 0x53380d13.toInt(),
        0x650a7354.toInt(), 0x766a0abb.toInt(), 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070.toInt(),
        0x19a4c116.toInt(), 0x1e376c08.toInt(), 0x2748774c.toInt(), 0x34b0bcb5.toInt(),
        0x391c0cb3.toInt(), 0x4ed8aa4a.toInt(), 0x5b9cca4f.toInt(), 0x682e6ff3.toInt(),
        0x748f82ee.toInt(), 0x78a5636f.toInt(), 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt()
    )

    private const val HEX_CHARS = "0123456789abcdef"

    fun digest(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "SHA-256 input range out of bounds: offset=$offset, length=$length, size=${bytes.size}"
        }
        val state = INITIAL_STATE.copyOf()
        val w = IntArray(64)

        var pos = offset
        val end = offset + length
        while (end - pos >= 64) {
            processBlock(bytes, pos, state, w)
            pos += 64
        }

        val remaining = end - pos
        val padLen = if (remaining < 56) 64 else 128
        val tail = ByteArray(padLen)
        bytes.copyInto(tail, destinationOffset = 0, startIndex = pos, endIndex = end)
        tail[remaining] = 0x80.toByte()

        val bitLength = length.toLong() * 8L
        val lenOffset = padLen - 8
        tail[lenOffset] = (bitLength ushr 56).toByte()
        tail[lenOffset + 1] = (bitLength ushr 48).toByte()
        tail[lenOffset + 2] = (bitLength ushr 40).toByte()
        tail[lenOffset + 3] = (bitLength ushr 32).toByte()
        tail[lenOffset + 4] = (bitLength ushr 24).toByte()
        tail[lenOffset + 5] = (bitLength ushr 16).toByte()
        tail[lenOffset + 6] = (bitLength ushr 8).toByte()
        tail[lenOffset + 7] = bitLength.toByte()

        processBlock(tail, 0, state, w)
        if (padLen == 128) {
            processBlock(tail, 64, state, w)
        }

        val out = ByteArray(32)
        for (i in 0 until 8) {
            val v = state[i]
            val o = i shl 2
            out[o] = (v ushr 24).toByte()
            out[o + 1] = (v ushr 16).toByte()
            out[o + 2] = (v ushr 8).toByte()
            out[o + 3] = v.toByte()
        }
        return out
    }

    fun digestHex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val raw = digest(bytes, offset, length)
        val chars = CharArray(64)
        for (i in raw.indices) {
            val b = raw[i].toInt() and 0xFF
            chars[i shl 1] = HEX_CHARS[b ushr 4]
            chars[(i shl 1) + 1] = HEX_CHARS[b and 0x0F]
        }
        return chars.concatToString()
    }

    private fun processBlock(block: ByteArray, offset: Int, state: IntArray, w: IntArray) {
        for (i in 0 until 16) {
            val o = offset + (i shl 2)
            w[i] = ((block[o].toInt() and 0xFF) shl 24) or
                ((block[o + 1].toInt() and 0xFF) shl 16) or
                ((block[o + 2].toInt() and 0xFF) shl 8) or
                (block[o + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val w15 = w[i - 15]
            val w2 = w[i - 2]
            val s0 = rotr(w15, 7) xor rotr(w15, 18) xor (w15 ushr 3)
            val s1 = rotr(w2, 17) xor rotr(w2, 19) xor (w2 ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }

        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]

        for (i in 0 until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + ROUND_CONSTANTS[i] + w[i]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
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

    private fun rotr(x: Int, bits: Int): Int = (x ushr bits) or (x shl (32 - bits))
}
