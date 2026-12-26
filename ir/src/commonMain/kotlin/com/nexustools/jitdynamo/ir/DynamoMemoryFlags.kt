package com.nexustools.jitdynamo.ir

/**
 * Bitfield encoding helpers for `MEM_LOAD_*`, `MEM_STORE_*`, `MEM_COPY`, `MEM_FILL`, and `MEM_LEN`
 * metadata stored in [DynamoInstruction.immLong].
 *
 * Bit layout:
 * - bit `0`: `readOnly` hint for effect analysis, GVN/CSE, and LICM.
 * - bits `1..4`: element byte scale (`0` = default byte offset on arenas / element index on typed arrays,
 *   `1` = explicit byte offset, `4` = 4-byte `I32` element scale, `8` = 8-byte `I64`/`F64` element scale).
 * - bits `8..63`: arena region identifier (`0` = default aliasing region).
 */
object DynamoMemoryFlags {
    const val READ_ONLY: Long = 1L
    const val SCALE_SHIFT: Int = 1
    const val SCALE_MASK: Long = 0xFL shl SCALE_SHIFT
    const val REGION_SHIFT: Int = 8

    fun encode(
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L
    ): Long {
        require(byteScale in 0..15) { "byteScale must be in 0..15 (was $byteScale)" }
        val roBit = if (readOnly) READ_ONLY else 0L
        val scaleBits = (byteScale.toLong() and 0xFL) shl SCALE_SHIFT
        val regionBits = regionId shl REGION_SHIFT
        return roBit or scaleBits or regionBits
    }

    fun isReadOnly(immLong: Long): Boolean = (immLong and READ_ONLY) != 0L

    fun byteScale(immLong: Long): Int = ((immLong ushr SCALE_SHIFT) and 0xFL).toInt()

    fun regionId(immLong: Long): Long = immLong ushr REGION_SHIFT
}
