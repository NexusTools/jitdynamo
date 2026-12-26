package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.spi.DynamoLinearArena

/**
 * Zero-copy structured binary frame codec over [DynamoLinearArena] and [ByteArray] for
 * high-throughput host/plugin capability calls.
 */
object DynamoBinaryFrameCodec {
    const val TAG_NULL: Int = 0
    const val TAG_BOOL: Int = 1
    const val TAG_I64: Int = 2
    const val TAG_F64: Int = 3
    const val TAG_UTF8: Int = 4
    const val TAG_BYTES: Int = 5
    const val TAG_LIST: Int = 6
    const val TAG_MAP: Int = 7

    const val DEFAULT_MAX_DEPTH: Int = 32

    fun encodeToBytes(value: Any?, maxDepth: Int = DEFAULT_MAX_DEPTH): ByteArray {
        val out = ByteArraySink()
        encodeValue(out, value, 0, maxDepth)
        return out.toByteArray()
    }

    fun decodeFromBytes(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        maxDepth: Int = DEFAULT_MAX_DEPTH
    ): Any? {
        if (offset < 0 || length < 0 || offset > bytes.size - length) {
            throw DynamoPluginException(
                "Binary frame byte range out of bounds: offset=$offset, length=$length, size=${bytes.size}"
            )
        }
        val src = ByteArraySource(bytes, offset, length)
        val result = decodeValue(src, 0, maxDepth)
        if (src.remaining != 0) {
            throw DynamoPluginException("Unexpected trailing bytes in binary frame: ${src.remaining}")
        }
        return result
    }

    fun encodeToArena(
        arena: DynamoLinearArena,
        offset: Int,
        capacity: Int,
        value: Any?,
        maxDepth: Int = DEFAULT_MAX_DEPTH
    ): Int {
        if (offset < 0 || capacity < 0 || offset > arena.byteLength - capacity) {
            throw DynamoPluginException(
                "Arena response region out of bounds: offset=$offset, capacity=$capacity, byteLength=${arena.byteLength}"
            )
        }
        val sink = ArenaSink(arena, offset, capacity)
        encodeValue(sink, value, 0, maxDepth)
        return sink.written
    }

    fun decodeFromArena(
        arena: DynamoLinearArena,
        offset: Int,
        length: Int,
        maxDepth: Int = DEFAULT_MAX_DEPTH
    ): Any? {
        if (offset < 0 || length < 0 || offset > arena.byteLength - length) {
            throw DynamoPluginException(
                "Arena request region out of bounds: offset=$offset, length=$length, byteLength=${arena.byteLength}"
            )
        }
        val src = ArenaSource(arena, offset, length)
        val result = decodeValue(src, 0, maxDepth)
        if (src.remaining != 0) {
            throw DynamoPluginException("Unexpected trailing bytes in arena binary frame: ${src.remaining}")
        }
        return result
    }

    private fun encodeValue(sink: FrameSink, value: Any?, depth: Int, maxDepth: Int) {
        if (depth > maxDepth) {
            throw DynamoPluginException("Binary frame nesting depth exceeded maxDepth $maxDepth")
        }
        when (value) {
            null -> sink.writeU8(TAG_NULL)
            is Boolean -> {
                sink.writeU8(TAG_BOOL)
                sink.writeU8(if (value) 1 else 0)
            }
            is Byte -> {
                sink.writeU8(TAG_I64)
                sink.writeI64(value.toLong())
            }
            is Short -> {
                sink.writeU8(TAG_I64)
                sink.writeI64(value.toLong())
            }
            is Int -> {
                sink.writeU8(TAG_I64)
                sink.writeI64(value.toLong())
            }
            is Long -> {
                sink.writeU8(TAG_I64)
                sink.writeI64(value)
            }
            is Float -> {
                sink.writeU8(TAG_F64)
                sink.writeF64(value.toDouble())
            }
            is Double -> {
                sink.writeU8(TAG_F64)
                sink.writeF64(value)
            }
            is String -> {
                val utf8 = value.encodeToByteArray()
                sink.writeU8(TAG_UTF8)
                sink.writeI32(utf8.size)
                sink.writeBytes(utf8)
            }
            is ByteArray -> {
                sink.writeU8(TAG_BYTES)
                sink.writeI32(value.size)
                sink.writeBytes(value)
            }
            is List<*> -> {
                sink.writeU8(TAG_LIST)
                sink.writeI32(value.size)
                for (item in value) {
                    encodeValue(sink, item, depth + 1, maxDepth)
                }
            }
            is Array<*> -> {
                sink.writeU8(TAG_LIST)
                sink.writeI32(value.size)
                for (item in value) {
                    encodeValue(sink, item, depth + 1, maxDepth)
                }
            }
            is Map<*, *> -> {
                sink.writeU8(TAG_MAP)
                sink.writeI32(value.size)
                for ((k, v) in value) {
                    encodeValue(sink, k, depth + 1, maxDepth)
                    encodeValue(sink, v, depth + 1, maxDepth)
                }
            }
            else -> throw DynamoPluginException("Unsupported binary frame value type: ${value::class.simpleName}")
        }
    }

    private fun decodeValue(src: FrameSource, depth: Int, maxDepth: Int): Any? {
        if (depth > maxDepth) {
            throw DynamoPluginException("Binary frame nesting depth exceeded maxDepth $maxDepth")
        }
        return when (val tag = src.readU8()) {
            TAG_NULL -> null
            TAG_BOOL -> {
                val b = src.readU8()
                if (b != 0 && b != 1) {
                    throw DynamoPluginException("Invalid boolean value byte in binary frame: $b")
                }
                b == 1
            }
            TAG_I64 -> src.readI64()
            TAG_F64 -> src.readF64()
            TAG_UTF8 -> {
                val len = src.readLength("UTF-8 string")
                src.readBytes(len).decodeToString()
            }
            TAG_BYTES -> {
                val len = src.readLength("byte array")
                src.readBytes(len)
            }
            TAG_LIST -> {
                val count = src.readLength("list")
                val list = ArrayList<Any?>(count)
                for (i in 0 until count) {
                    list.add(decodeValue(src, depth + 1, maxDepth))
                }
                list
            }
            TAG_MAP -> {
                val count = src.readLength("map")
                val map = LinkedHashMap<Any?, Any?>(count)
                for (i in 0 until count) {
                    val key = decodeValue(src, depth + 1, maxDepth)
                    val value = decodeValue(src, depth + 1, maxDepth)
                    map[key] = value
                }
                map
            }
            else -> throw DynamoPluginException("Unknown binary frame tag: $tag")
        }
    }

    private interface FrameSink {
        fun writeU8(value: Int)
        fun writeI32(value: Int)
        fun writeI64(value: Long)
        fun writeF64(value: Double)
        fun writeBytes(data: ByteArray)
    }

    private interface FrameSource {
        val remaining: Int
        fun readU8(): Int
        fun readI32(): Int
        fun readI64(): Long
        fun readF64(): Double
        fun readLength(label: String): Int
        fun readBytes(length: Int): ByteArray
    }

    private class ByteArraySink : FrameSink {
        private var buf = ByteArray(64)
        private var size = 0

        private fun ensure(extra: Int) {
            val needed = size + extra
            if (needed <= buf.size) return
            var next = buf.size
            while (next < needed) {
                next = if (next <= Int.MAX_VALUE / 2) next * 2 else Int.MAX_VALUE
            }
            buf = buf.copyOf(next)
        }

        override fun writeU8(value: Int) {
            ensure(1)
            buf[size++] = value.toByte()
        }

        override fun writeI32(value: Int) {
            ensure(4)
            buf[size++] = (value ushr 24).toByte()
            buf[size++] = (value ushr 16).toByte()
            buf[size++] = (value ushr 8).toByte()
            buf[size++] = value.toByte()
        }

        override fun writeI64(value: Long) {
            ensure(8)
            buf[size++] = (value ushr 56).toByte()
            buf[size++] = (value ushr 48).toByte()
            buf[size++] = (value ushr 40).toByte()
            buf[size++] = (value ushr 32).toByte()
            buf[size++] = (value ushr 24).toByte()
            buf[size++] = (value ushr 16).toByte()
            buf[size++] = (value ushr 8).toByte()
            buf[size++] = value.toByte()
        }

        override fun writeF64(value: Double) {
            writeI64(value.toRawBits())
        }

        override fun writeBytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buf, destinationOffset = size)
            size += data.size
        }

        fun toByteArray(): ByteArray = buf.copyOf(size)
    }

    private class ArenaSink(
        private val arena: DynamoLinearArena,
        private val baseOffset: Int,
        private val capacity: Int
    ) : FrameSink {
        var written: Int = 0
            private set

        private fun requireCapacity(count: Int) {
            if (count < 0 || count > capacity - written) {
                throw DynamoPluginException(
                    "Binary frame exceeds arena response capacity: need $count bytes, remaining=${capacity - written}"
                )
            }
        }

        override fun writeU8(value: Int) {
            requireCapacity(1)
            arena.writeU8(baseOffset + written, value)
            written += 1
        }

        override fun writeI32(value: Int) {
            requireCapacity(4)
            val o = baseOffset + written
            arena.writeU8(o, value ushr 24)
            arena.writeU8(o + 1, value ushr 16)
            arena.writeU8(o + 2, value ushr 8)
            arena.writeU8(o + 3, value)
            written += 4
        }

        override fun writeI64(value: Long) {
            requireCapacity(8)
            val o = baseOffset + written
            arena.writeU8(o, (value ushr 56).toInt())
            arena.writeU8(o + 1, (value ushr 48).toInt())
            arena.writeU8(o + 2, (value ushr 40).toInt())
            arena.writeU8(o + 3, (value ushr 32).toInt())
            arena.writeU8(o + 4, (value ushr 24).toInt())
            arena.writeU8(o + 5, (value ushr 16).toInt())
            arena.writeU8(o + 6, (value ushr 8).toInt())
            arena.writeU8(o + 7, value.toInt())
            written += 8
        }

        override fun writeF64(value: Double) {
            writeI64(value.toRawBits())
        }

        override fun writeBytes(data: ByteArray) {
            requireCapacity(data.size)
            val o = baseOffset + written
            for (i in data.indices) {
                arena.writeU8(o + i, data[i].toInt() and 0xFF)
            }
            written += data.size
        }
    }

    private class ByteArraySource(
        private val bytes: ByteArray,
        startOffset: Int,
        length: Int
    ) : FrameSource {
        private var pos = startOffset
        private val end = startOffset + length

        override val remaining: Int
            get() = end - pos

        private fun requireRemaining(count: Int) {
            if (count < 0 || count > remaining) {
                throw DynamoPluginException("Truncated binary frame: need $count bytes, remaining=$remaining")
            }
        }

        override fun readU8(): Int {
            requireRemaining(1)
            return bytes[pos++].toInt() and 0xFF
        }

        override fun readI32(): Int {
            requireRemaining(4)
            val b0 = bytes[pos++].toInt() and 0xFF
            val b1 = bytes[pos++].toInt() and 0xFF
            val b2 = bytes[pos++].toInt() and 0xFF
            val b3 = bytes[pos++].toInt() and 0xFF
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        override fun readI64(): Long {
            val hi = readI32().toLong() and 0xFFFFFFFFL
            val lo = readI32().toLong() and 0xFFFFFFFFL
            return (hi shl 32) or lo
        }

        override fun readF64(): Double = Double.fromBits(readI64())

        override fun readLength(label: String): Int {
            val len = readI32()
            if (len < 0 || len > remaining) {
                throw DynamoPluginException("Invalid binary frame $label length $len (remaining=$remaining)")
            }
            return len
        }

        override fun readBytes(length: Int): ByteArray {
            requireRemaining(length)
            val out = bytes.copyOfRange(pos, pos + length)
            pos += length
            return out
        }
    }

    private class ArenaSource(
        private val arena: DynamoLinearArena,
        startOffset: Int,
        length: Int
    ) : FrameSource {
        private var pos = startOffset
        private val end = startOffset + length

        override val remaining: Int
            get() = end - pos

        private fun requireRemaining(count: Int) {
            if (count < 0 || count > remaining) {
                throw DynamoPluginException("Truncated arena binary frame: need $count bytes, remaining=$remaining")
            }
        }

        override fun readU8(): Int {
            requireRemaining(1)
            return arena.readU8(pos++)
        }

        override fun readI32(): Int {
            requireRemaining(4)
            val b0 = arena.readU8(pos++)
            val b1 = arena.readU8(pos++)
            val b2 = arena.readU8(pos++)
            val b3 = arena.readU8(pos++)
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        override fun readI64(): Long {
            val hi = readI32().toLong() and 0xFFFFFFFFL
            val lo = readI32().toLong() and 0xFFFFFFFFL
            return (hi shl 32) or lo
        }

        override fun readF64(): Double = Double.fromBits(readI64())

        override fun readLength(label: String): Int {
            val len = readI32()
            if (len < 0 || len > remaining) {
                throw DynamoPluginException("Invalid arena binary frame $label length $len (remaining=$remaining)")
            }
            return len
        }

        override fun readBytes(length: Int): ByteArray {
            requireRemaining(length)
            val out = ByteArray(length)
            for (i in 0 until length) {
                out[i] = arena.readU8(pos + i).toByte()
            }
            pos += length
            return out
        }
    }
}
