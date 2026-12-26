@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.spi

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.get
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import kotlinx.cinterop.value
import platform.posix.memcpy
import platform.posix.memmove
import platform.posix.memset
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal actual class ArenaBacking actual constructor(initialCapacity: Int) : AutoCloseable {
    private var ptr: CArrayPointer<ByteVar>? = allocZeroed(initialCapacity)
    private var currentCapacity: Int = initialCapacity
    private val closedRef = AtomicBoolean(false)

    actual val capacity: Int
        get() = if (closedRef.load()) 0 else currentCapacity

    actual val isClosed: Boolean
        get() = closedRef.load()

    private fun requirePtr(): CArrayPointer<ByteVar> {
        if (closedRef.load()) throw IllegalStateException("DynamoLinearArena is closed")
        return ptr ?: throw IllegalStateException("DynamoLinearArena is closed")
    }

    actual fun readF64(byteOffset: Int): Double = Double.fromBits(readI64(byteOffset))

    actual fun writeF64(byteOffset: Int, value: Double) {
        writeI64(byteOffset, value.toRawBits())
    }

    actual fun readI32(byteOffset: Int): Int {
        val p = requirePtr()
        if ((byteOffset and 3) == 0) {
            return (p + byteOffset)!!.reinterpret<IntVar>().pointed.value
        }
        return (p[byteOffset].toInt() and 0xFF) or
            ((p[byteOffset + 1].toInt() and 0xFF) shl 8) or
            ((p[byteOffset + 2].toInt() and 0xFF) shl 16) or
            ((p[byteOffset + 3].toInt() and 0xFF) shl 24)
    }

    actual fun writeI32(byteOffset: Int, value: Int) {
        val p = requirePtr()
        if ((byteOffset and 3) == 0) {
            (p + byteOffset)!!.reinterpret<IntVar>().pointed.value = value
            return
        }
        p[byteOffset] = (value and 0xFF).toByte()
        p[byteOffset + 1] = ((value ushr 8) and 0xFF).toByte()
        p[byteOffset + 2] = ((value ushr 16) and 0xFF).toByte()
        p[byteOffset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    actual fun readI64(byteOffset: Int): Long {
        val p = requirePtr()
        if ((byteOffset and 7) == 0) {
            return (p + byteOffset)!!.reinterpret<LongVar>().pointed.value
        }
        return (p[byteOffset].toLong() and 0xFFL) or
            ((p[byteOffset + 1].toLong() and 0xFFL) shl 8) or
            ((p[byteOffset + 2].toLong() and 0xFFL) shl 16) or
            ((p[byteOffset + 3].toLong() and 0xFFL) shl 24) or
            ((p[byteOffset + 4].toLong() and 0xFFL) shl 32) or
            ((p[byteOffset + 5].toLong() and 0xFFL) shl 40) or
            ((p[byteOffset + 6].toLong() and 0xFFL) shl 48) or
            ((p[byteOffset + 7].toLong() and 0xFFL) shl 56)
    }

    actual fun writeI64(byteOffset: Int, value: Long) {
        val p = requirePtr()
        if ((byteOffset and 7) == 0) {
            (p + byteOffset)!!.reinterpret<LongVar>().pointed.value = value
            return
        }
        p[byteOffset] = (value and 0xFFL).toByte()
        p[byteOffset + 1] = ((value ushr 8) and 0xFFL).toByte()
        p[byteOffset + 2] = ((value ushr 16) and 0xFFL).toByte()
        p[byteOffset + 3] = ((value ushr 24) and 0xFFL).toByte()
        p[byteOffset + 4] = ((value ushr 32) and 0xFFL).toByte()
        p[byteOffset + 5] = ((value ushr 40) and 0xFFL).toByte()
        p[byteOffset + 6] = ((value ushr 48) and 0xFFL).toByte()
        p[byteOffset + 7] = ((value ushr 56) and 0xFFL).toByte()
    }

    actual fun readU8(byteOffset: Int): Int = requirePtr()[byteOffset].toInt() and 0xFF

    actual fun writeU8(byteOffset: Int, value: Int) {
        requirePtr()[byteOffset] = (value and 0xFF).toByte()
    }

    actual fun readI8(byteOffset: Int): Int = requirePtr()[byteOffset].toInt()

    actual fun readI16(byteOffset: Int): Int {
        val p = requirePtr()
        return ((p[byteOffset].toInt() and 0xFF) or ((p[byteOffset + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
    }

    actual fun readU16(byteOffset: Int): Int {
        val p = requirePtr()
        return (p[byteOffset].toInt() and 0xFF) or ((p[byteOffset + 1].toInt() and 0xFF) shl 8)
    }

    actual fun writeI16(byteOffset: Int, value: Int) {
        val p = requirePtr()
        p[byteOffset] = (value and 0xFF).toByte()
        p[byteOffset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    actual fun readF32(byteOffset: Int): Float = Float.fromBits(readI32(byteOffset))

    actual fun writeF32(byteOffset: Int, value: Float) {
        writeI32(byteOffset, value.toRawBits())
    }

    actual fun fillBytes(byteOffset: Int, length: Int, value: Byte) {
        val p = requirePtr()
        if (length > 0) {
            memset(p + byteOffset, value.toInt() and 0xFF, length.convert())
        }
    }

    actual fun copyRange(dstByteOffset: Int, srcByteOffset: Int, length: Int) {
        val p = requirePtr()
        if (length > 0 && dstByteOffset != srcByteOffset) {
            memmove(p + dstByteOffset, p + srcByteOffset, length.convert())
        }
    }

    actual fun growCapacity(newCapacity: Int, preservedBytes: Int) {
        val old = requirePtr()
        val next = allocZeroed(newCapacity)
        val count = minOf(preservedBytes, currentCapacity, newCapacity)
        if (count > 0) {
            memcpy(next, old, count.convert())
        }
        ptr = next
        currentCapacity = newCapacity
        nativeHeap.free(old)
    }

    actual fun nativeAddressOrZero(): Long =
        if (closedRef.load()) 0L else ptr?.toLong() ?: 0L

    actual fun platformBackingOrNull(): Any? = null

    actual override fun close() {
        if (!closedRef.compareAndSet(false, true)) return
        val old = ptr
        ptr = null
        currentCapacity = 0
        if (old != null) {
            nativeHeap.free(old)
        }
    }

    companion object {
        private fun allocZeroed(capacity: Int): CArrayPointer<ByteVar> {
            val allocated = nativeHeap.allocArray<ByteVar>(capacity)
            if (capacity > 0) {
                memset(allocated, 0, capacity.convert())
            }
            return allocated
        }
    }
}
