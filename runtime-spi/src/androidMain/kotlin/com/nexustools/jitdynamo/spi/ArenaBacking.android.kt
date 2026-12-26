package com.nexustools.jitdynamo.spi

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal actual class ArenaBacking actual constructor(initialCapacity: Int) : AutoCloseable {
    private var buffer: ByteBuffer? = allocDirect(initialCapacity)
    private var closed = false

    actual val capacity: Int
        get() = buffer?.capacity() ?: 0

    actual val isClosed: Boolean
        get() = closed

    private fun buf(): ByteBuffer = buffer ?: throw IllegalStateException("DynamoLinearArena is closed")

    actual fun readF64(byteOffset: Int): Double = buf().getDouble(byteOffset)

    actual fun writeF64(byteOffset: Int, value: Double) {
        buf().putDouble(byteOffset, value)
    }

    actual fun readI32(byteOffset: Int): Int = buf().getInt(byteOffset)

    actual fun writeI32(byteOffset: Int, value: Int) {
        buf().putInt(byteOffset, value)
    }

    actual fun readI64(byteOffset: Int): Long = buf().getLong(byteOffset)

    actual fun writeI64(byteOffset: Int, value: Long) {
        buf().putLong(byteOffset, value)
    }

    actual fun readU8(byteOffset: Int): Int = buf().get(byteOffset).toInt() and 0xFF

    actual fun writeU8(byteOffset: Int, value: Int) {
        buf().put(byteOffset, (value and 0xFF).toByte())
    }

    actual fun readI8(byteOffset: Int): Int = buf().get(byteOffset).toInt()

    actual fun readI16(byteOffset: Int): Int = buf().getShort(byteOffset).toInt()

    actual fun readU16(byteOffset: Int): Int = buf().getShort(byteOffset).toInt() and 0xFFFF

    actual fun writeI16(byteOffset: Int, value: Int) {
        buf().putShort(byteOffset, value.toShort())
    }

    actual fun readF32(byteOffset: Int): Float = buf().getFloat(byteOffset)

    actual fun writeF32(byteOffset: Int, value: Float) {
        buf().putFloat(byteOffset, value)
    }

    actual fun fillBytes(byteOffset: Int, length: Int, value: Byte) {
        val b = buf()
        var pos = 0
        if (length >= 8) {
            val patternByte = value.toLong() and 0xFFL
            val patternWord = patternByte * 0x0101010101010101L
            val limit = length and -8
            while (pos < limit) {
                b.putLong(byteOffset + pos, patternWord)
                pos += 8
            }
        }
        while (pos < length) {
            b.put(byteOffset + pos, value)
            pos++
        }
    }

    actual fun copyRange(dstByteOffset: Int, srcByteOffset: Int, length: Int) {
        val b = buf()
        if (dstByteOffset < srcByteOffset) {
            if (srcByteOffset - dstByteOffset >= 8) {
                var pos = 0
                val limit = length and -8
                while (pos < limit) {
                    b.putLong(dstByteOffset + pos, b.getLong(srcByteOffset + pos))
                    pos += 8
                }
                while (pos < length) {
                    b.put(dstByteOffset + pos, b.get(srcByteOffset + pos))
                    pos++
                }
            } else {
                for (i in 0 until length) {
                    b.put(dstByteOffset + i, b.get(srcByteOffset + i))
                }
            }
        } else if (dstByteOffset > srcByteOffset) {
            if (dstByteOffset - srcByteOffset >= 8) {
                var pos = length - 8
                while (pos >= 0) {
                    b.putLong(dstByteOffset + pos, b.getLong(srcByteOffset + pos))
                    pos -= 8
                }
                for (i in (length and 7) - 1 downTo 0) {
                    b.put(dstByteOffset + i, b.get(srcByteOffset + i))
                }
            } else {
                for (i in length - 1 downTo 0) {
                    b.put(dstByteOffset + i, b.get(srcByteOffset + i))
                }
            }
        }
    }

    actual fun growCapacity(newCapacity: Int, preservedBytes: Int) {
        val old = buf()
        val next = allocDirect(newCapacity)
        val count = minOf(preservedBytes, old.capacity(), newCapacity)
        if (count > 0) {
            val src = old.duplicate()
            src.position(0)
            src.limit(count)
            next.put(src)
            next.clear()
        }
        buffer = next
    }

    actual fun nativeAddressOrZero(): Long = 0L

    actual fun platformBackingOrNull(): Any? = if (closed) null else buffer

    actual override fun close() {
        closed = true
        buffer = null
    }

    private companion object {
        private fun allocDirect(capacity: Int): ByteBuffer =
            ByteBuffer.allocateDirect(capacity).order(ByteOrder.LITTLE_ENDIAN)
    }
}
