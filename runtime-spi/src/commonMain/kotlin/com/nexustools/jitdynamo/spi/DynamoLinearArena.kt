package com.nexustools.jitdynamo.spi

/**
 * Contiguous aligned multi-view numerical memory buffer (`U8`, `I32`, `I64`, `F64`) shared
 * across interpreter, JVM, Native, and Wasm execution tiers.
 */
class DynamoLinearArena(initialByteLength: Int = 4096) : AutoCloseable {
    init {
        require(initialByteLength >= 0) { "initialByteLength must be >= 0 (was $initialByteLength)" }
    }

    private var logicalByteLength: Int = initialByteLength
    private val backing: ArenaBacking = ArenaBacking(alignCapacity(initialByteLength))

    val byteLength: Int
        get() = if (backing.isClosed) 0 else logicalByteLength

    val f64Length: Int
        get() = byteLength ushr 3

    val i32Length: Int
        get() = byteLength ushr 2

    val i64Length: Int
        get() = byteLength ushr 3

    val isClosed: Boolean
        get() = backing.isClosed

    fun readF64(byteOffset: Int): Double {
        checkBounds(byteOffset, 8)
        return backing.readF64(byteOffset)
    }

    fun writeF64(byteOffset: Int, value: Double) {
        checkBounds(byteOffset, 8)
        backing.writeF64(byteOffset, value)
    }

    fun readF64At(elementIndex: Int): Double {
        checkElementIndex(elementIndex, 3)
        return readF64(elementIndex shl 3)
    }

    fun writeF64At(elementIndex: Int, value: Double) {
        checkElementIndex(elementIndex, 3)
        writeF64(elementIndex shl 3, value)
    }

    fun readI32(byteOffset: Int): Int {
        checkBounds(byteOffset, 4)
        return backing.readI32(byteOffset)
    }

    fun writeI32(byteOffset: Int, value: Int) {
        checkBounds(byteOffset, 4)
        backing.writeI32(byteOffset, value)
    }

    fun readI32At(elementIndex: Int): Int {
        checkElementIndex(elementIndex, 2)
        return readI32(elementIndex shl 2)
    }

    fun writeI32At(elementIndex: Int, value: Int) {
        checkElementIndex(elementIndex, 2)
        writeI32(elementIndex shl 2, value)
    }

    fun readI64(byteOffset: Int): Long {
        checkBounds(byteOffset, 8)
        return backing.readI64(byteOffset)
    }

    fun writeI64(byteOffset: Int, value: Long) {
        checkBounds(byteOffset, 8)
        backing.writeI64(byteOffset, value)
    }

    fun readI64At(elementIndex: Int): Long {
        checkElementIndex(elementIndex, 3)
        return readI64(elementIndex shl 3)
    }

    fun writeI64At(elementIndex: Int, value: Long) {
        checkElementIndex(elementIndex, 3)
        writeI64(elementIndex shl 3, value)
    }

    fun readU8(byteOffset: Int): Int {
        checkBounds(byteOffset, 1)
        return backing.readU8(byteOffset)
    }

    fun writeU8(byteOffset: Int, value: Int) {
        checkBounds(byteOffset, 1)
        backing.writeU8(byteOffset, value)
    }

    fun readI8(byteOffset: Int): Int {
        checkBounds(byteOffset, 1)
        return backing.readI8(byteOffset)
    }

    fun readI16(byteOffset: Int): Int {
        checkBounds(byteOffset, 2)
        return backing.readI16(byteOffset)
    }

    fun readU16(byteOffset: Int): Int {
        checkBounds(byteOffset, 2)
        return backing.readU16(byteOffset)
    }

    fun writeI16(byteOffset: Int, value: Int) {
        checkBounds(byteOffset, 2)
        backing.writeI16(byteOffset, value)
    }

    fun readF32(byteOffset: Int): Float {
        checkBounds(byteOffset, 4)
        return backing.readF32(byteOffset)
    }

    fun writeF32(byteOffset: Int, value: Float) {
        checkBounds(byteOffset, 4)
        backing.writeF32(byteOffset, value)
    }

    fun copyFromDoubleArray(
        src: DoubleArray,
        dstByteOffset: Int = 0,
        srcIndex: Int = 0,
        count: Int = src.size - srcIndex
    ) {
        require(srcIndex >= 0 && count >= 0 && srcIndex <= src.size - count) {
            "Source DoubleArray range out of bounds: srcIndex=$srcIndex, count=$count, size=${src.size}"
        }
        checkElementCountBytes(dstByteOffset, count, 3)
        var off = dstByteOffset
        for (i in srcIndex until (srcIndex + count)) {
            backing.writeF64(off, src[i])
            off += 8
        }
    }

    fun copyToDoubleArray(
        dst: DoubleArray,
        srcByteOffset: Int = 0,
        dstIndex: Int = 0,
        count: Int = dst.size - dstIndex
    ) {
        require(dstIndex >= 0 && count >= 0 && dstIndex <= dst.size - count) {
            "Destination DoubleArray range out of bounds: dstIndex=$dstIndex, count=$count, size=${dst.size}"
        }
        checkElementCountBytes(srcByteOffset, count, 3)
        var off = srcByteOffset
        for (i in dstIndex until (dstIndex + count)) {
            dst[i] = backing.readF64(off)
            off += 8
        }
    }

    fun copyFromIntArray(
        src: IntArray,
        dstByteOffset: Int = 0,
        srcIndex: Int = 0,
        count: Int = src.size - srcIndex
    ) {
        require(srcIndex >= 0 && count >= 0 && srcIndex <= src.size - count) {
            "Source IntArray range out of bounds: srcIndex=$srcIndex, count=$count, size=${src.size}"
        }
        checkElementCountBytes(dstByteOffset, count, 2)
        var off = dstByteOffset
        for (i in srcIndex until (srcIndex + count)) {
            backing.writeI32(off, src[i])
            off += 4
        }
    }

    fun copyToIntArray(
        dst: IntArray,
        srcByteOffset: Int = 0,
        dstIndex: Int = 0,
        count: Int = dst.size - dstIndex
    ) {
        require(dstIndex >= 0 && count >= 0 && dstIndex <= dst.size - count) {
            "Destination IntArray range out of bounds: dstIndex=$dstIndex, count=$count, size=${dst.size}"
        }
        checkElementCountBytes(srcByteOffset, count, 2)
        var off = srcByteOffset
        for (i in dstIndex until (dstIndex + count)) {
            dst[i] = backing.readI32(off)
            off += 4
        }
    }

    fun fillBytes(byteOffset: Int, length: Int, value: Byte = 0) {
        checkBounds(byteOffset, length)
        if (length > 0) {
            backing.fillBytes(byteOffset, length, value)
        }
    }

    fun copyRange(dstByteOffset: Int, srcByteOffset: Int, length: Int) {
        checkBounds(dstByteOffset, length)
        checkBounds(srcByteOffset, length)
        if (length > 0 && dstByteOffset != srcByteOffset) {
            backing.copyRange(dstByteOffset, srcByteOffset, length)
        }
    }

    fun grow(minBytes: Int) {
        checkOpen()
        require(minBytes >= 0) { "minBytes must be >= 0 (was $minBytes)" }
        if (minBytes <= logicalByteLength) return
        if (minBytes > backing.capacity) {
            val doubled = if (backing.capacity <= Int.MAX_VALUE / 2) backing.capacity * 2 else Int.MAX_VALUE
            val targetCap = alignCapacity(maxOf(minBytes, doubled))
            backing.growCapacity(targetCap, logicalByteLength)
        } else {
            backing.fillBytes(logicalByteLength, minBytes - logicalByteLength, 0)
        }
        logicalByteLength = minBytes
    }

    fun growBounded(deltaBytes: Int, maxBytes: Int): Int {
        checkOpen()
        if (deltaBytes < 0 || maxBytes < 0) return -1
        val prev = logicalByteLength
        if (deltaBytes > Int.MAX_VALUE - prev) return -1
        val target = prev + deltaBytes
        if (target > maxBytes) return -1
        if (deltaBytes > 0) {
            grow(target)
        }
        return prev
    }

    fun nativeAddressOrZero(): Long = backing.nativeAddressOrZero()

    fun platformBackingOrNull(): Any? = if (backing.isClosed) null else backing.platformBackingOrNull()

    override fun close() {
        logicalByteLength = 0
        backing.close()
    }

    private fun checkOpen() {
        if (backing.isClosed) {
            throw IllegalStateException("DynamoLinearArena is closed")
        }
    }

    private fun checkBounds(byteOffset: Int, width: Int) {
        checkOpen()
        if (byteOffset < 0 || width < 0 || byteOffset > logicalByteLength - width) {
            throw IndexOutOfBoundsException(
                "Arena access out of bounds: offset=$byteOffset, width=$width, byteLength=$logicalByteLength"
            )
        }
    }

    private fun checkElementIndex(elementIndex: Int, shift: Int) {
        checkOpen()
        val maxIndex = Int.MAX_VALUE ushr shift
        if (elementIndex < 0 || elementIndex > maxIndex) {
            throw IndexOutOfBoundsException(
                "Arena element index out of bounds: index=$elementIndex, byteLength=$logicalByteLength"
            )
        }
    }

    private fun checkElementCountBytes(byteOffset: Int, count: Int, shift: Int) {
        checkOpen()
        val maxCount = Int.MAX_VALUE ushr shift
        if (count < 0 || count > maxCount) {
            throw IndexOutOfBoundsException(
                "Arena element count out of bounds: count=$count, byteLength=$logicalByteLength"
            )
        }
        checkBounds(byteOffset, count shl shift)
    }

    private companion object {
        private fun alignCapacity(requested: Int): Int {
            if (requested <= 8) return 8
            if (requested > Int.MAX_VALUE - 7) return Int.MAX_VALUE
            return (requested + 7) and -8
        }
    }
}
