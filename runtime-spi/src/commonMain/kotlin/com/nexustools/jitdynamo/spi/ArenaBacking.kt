package com.nexustools.jitdynamo.spi

/**
 * Platform storage backend for [DynamoLinearArena] providing little-endian contiguous
 * numerical memory access and optional pinned off-heap native address exposure.
 */
internal expect class ArenaBacking(initialCapacity: Int) : AutoCloseable {
    val capacity: Int
    val isClosed: Boolean

    fun readF64(byteOffset: Int): Double
    fun writeF64(byteOffset: Int, value: Double)
    fun readI32(byteOffset: Int): Int
    fun writeI32(byteOffset: Int, value: Int)
    fun readI64(byteOffset: Int): Long
    fun writeI64(byteOffset: Int, value: Long)
    fun readU8(byteOffset: Int): Int
    fun writeU8(byteOffset: Int, value: Int)
    fun readI8(byteOffset: Int): Int
    fun readI16(byteOffset: Int): Int
    fun readU16(byteOffset: Int): Int
    fun writeI16(byteOffset: Int, value: Int)
    fun readF32(byteOffset: Int): Float
    fun writeF32(byteOffset: Int, value: Float)
    fun fillBytes(byteOffset: Int, length: Int, value: Byte)
    fun copyRange(dstByteOffset: Int, srcByteOffset: Int, length: Int)
    fun growCapacity(newCapacity: Int, preservedBytes: Int)
    fun nativeAddressOrZero(): Long
    fun platformBackingOrNull(): Any?
    override fun close()
}
