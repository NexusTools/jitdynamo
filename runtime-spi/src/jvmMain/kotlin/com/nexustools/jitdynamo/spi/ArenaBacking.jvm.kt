package com.nexustools.jitdynamo.spi

internal actual class ArenaBacking actual constructor(initialCapacity: Int) : AutoCloseable {
    private var bytes: ByteArray? = ByteArray(initialCapacity)
    private var closed = false

    actual val capacity: Int
        get() = bytes?.size ?: 0

    actual val isClosed: Boolean
        get() = closed

    private fun buf(): ByteArray = bytes ?: throw IllegalStateException("DynamoLinearArena is closed")

    actual fun readF64(byteOffset: Int): Double = Double.fromBits(readI64(byteOffset))

    actual fun writeF64(byteOffset: Int, value: Double) {
        writeI64(byteOffset, value.toRawBits())
    }

    actual fun readI32(byteOffset: Int): Int {
        val b = buf()
        return (b[byteOffset].toInt() and 0xFF) or
            ((b[byteOffset + 1].toInt() and 0xFF) shl 8) or
            ((b[byteOffset + 2].toInt() and 0xFF) shl 16) or
            ((b[byteOffset + 3].toInt() and 0xFF) shl 24)
    }

    actual fun writeI32(byteOffset: Int, value: Int) {
        val b = buf()
        b[byteOffset] = (value and 0xFF).toByte()
        b[byteOffset + 1] = ((value ushr 8) and 0xFF).toByte()
        b[byteOffset + 2] = ((value ushr 16) and 0xFF).toByte()
        b[byteOffset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    actual fun readI64(byteOffset: Int): Long {
        val b = buf()
        return (b[byteOffset].toLong() and 0xFFL) or
            ((b[byteOffset + 1].toLong() and 0xFFL) shl 8) or
            ((b[byteOffset + 2].toLong() and 0xFFL) shl 16) or
            ((b[byteOffset + 3].toLong() and 0xFFL) shl 24) or
            ((b[byteOffset + 4].toLong() and 0xFFL) shl 32) or
            ((b[byteOffset + 5].toLong() and 0xFFL) shl 40) or
            ((b[byteOffset + 6].toLong() and 0xFFL) shl 48) or
            ((b[byteOffset + 7].toLong() and 0xFFL) shl 56)
    }

    actual fun writeI64(byteOffset: Int, value: Long) {
        val b = buf()
        b[byteOffset] = (value and 0xFFL).toByte()
        b[byteOffset + 1] = ((value ushr 8) and 0xFFL).toByte()
        b[byteOffset + 2] = ((value ushr 16) and 0xFFL).toByte()
        b[byteOffset + 3] = ((value ushr 24) and 0xFFL).toByte()
        b[byteOffset + 4] = ((value ushr 32) and 0xFFL).toByte()
        b[byteOffset + 5] = ((value ushr 40) and 0xFFL).toByte()
        b[byteOffset + 6] = ((value ushr 48) and 0xFFL).toByte()
        b[byteOffset + 7] = ((value ushr 56) and 0xFFL).toByte()
    }

    actual fun readU8(byteOffset: Int): Int = buf()[byteOffset].toInt() and 0xFF

    actual fun writeU8(byteOffset: Int, value: Int) {
        buf()[byteOffset] = (value and 0xFF).toByte()
    }

    actual fun readI8(byteOffset: Int): Int = buf()[byteOffset].toInt()

    actual fun readI16(byteOffset: Int): Int {
        val b = buf()
        return ((b[byteOffset].toInt() and 0xFF) or ((b[byteOffset + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
    }

    actual fun readU16(byteOffset: Int): Int {
        val b = buf()
        return (b[byteOffset].toInt() and 0xFF) or ((b[byteOffset + 1].toInt() and 0xFF) shl 8)
    }

    actual fun writeI16(byteOffset: Int, value: Int) {
        val b = buf()
        b[byteOffset] = (value and 0xFF).toByte()
        b[byteOffset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    actual fun readF32(byteOffset: Int): Float = Float.fromBits(readI32(byteOffset))

    actual fun writeF32(byteOffset: Int, value: Float) {
        writeI32(byteOffset, value.toRawBits())
    }

    actual fun fillBytes(byteOffset: Int, length: Int, value: Byte) {
        buf().fill(value, byteOffset, byteOffset + length)
    }

    actual fun copyRange(dstByteOffset: Int, srcByteOffset: Int, length: Int) {
        val b = buf()
        b.copyInto(b, destinationOffset = dstByteOffset, startIndex = srcByteOffset, endIndex = srcByteOffset + length)
    }

    actual fun growCapacity(newCapacity: Int, preservedBytes: Int) {
        val old = buf()
        val next = ByteArray(newCapacity)
        val count = minOf(preservedBytes, old.size, newCapacity)
        if (count > 0) {
            old.copyInto(next, destinationOffset = 0, startIndex = 0, endIndex = count)
        }
        bytes = next
    }

    actual fun nativeAddressOrZero(): Long = 0L

    actual fun platformBackingOrNull(): Any? = null

    actual override fun close() {
        closed = true
        bytes = null
    }
}
