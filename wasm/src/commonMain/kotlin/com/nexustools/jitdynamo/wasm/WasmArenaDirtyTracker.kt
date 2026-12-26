package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.spi.DynamoLinearArena

/**
 * Tracks mutated `[startOffset, endOffset)` byte intervals on a [DynamoLinearArena], coalesces
 * overlapping or adjacent spans, extracts compact [WasmHostTransport.DirtySlice] payloads, and
 * resets after synchronization.
 */
class WasmArenaDirtyTracker {
    data class ByteRange(val startOffset: Int, val endOffset: Int) {
        init {
            require(startOffset >= 0) { "startOffset must be >= 0 (was $startOffset)" }
            require(endOffset >= startOffset) { "endOffset ($endOffset) must be >= startOffset ($startOffset)" }
        }

        val byteLength: Int
            get() = endOffset - startOffset
    }

    private val ranges = ArrayList<ByteRange>()

    val isEmpty: Boolean
        get() = ranges.isEmpty()

    val rangeCount: Int
        get() = ranges.size

    fun markDirty(byteOffset: Int, byteLength: Int) {
        require(byteOffset >= 0) { "byteOffset must be >= 0 (was $byteOffset)" }
        require(byteLength >= 0) { "byteLength must be >= 0 (was $byteLength)" }
        if (byteLength == 0) return
        val endOffset = byteOffset + byteLength
        require(endOffset >= byteOffset) { "Dirty range overflow: byteOffset=$byteOffset, byteLength=$byteLength" }
        insertAndCoalesce(byteOffset, endOffset)
    }

    fun markAllDirty(arena: DynamoLinearArena) {
        ranges.clear()
        val len = arena.byteLength
        if (len > 0) {
            ranges.add(ByteRange(0, len))
        }
    }

    fun coalescedRanges(): List<ByteRange> = ranges.toList()

    fun extractSlices(arena: DynamoLinearArena): List<WasmHostTransport.DirtySlice> {
        if (ranges.isEmpty()) return emptyList()
        val arenaLen = arena.byteLength
        val out = ArrayList<WasmHostTransport.DirtySlice>(ranges.size)
        for (range in ranges) {
            val start = range.startOffset.coerceAtMost(arenaLen)
            val end = range.endOffset.coerceAtMost(arenaLen)
            val len = end - start
            if (len <= 0) continue
            out.add(WasmHostTransport.DirtySlice(start, readArenaRange(arena, start, len)))
        }
        return out
    }

    fun drainSlices(arena: DynamoLinearArena): List<WasmHostTransport.DirtySlice> {
        val slices = extractSlices(arena)
        reset()
        return slices
    }

    fun reset() {
        ranges.clear()
    }

    private fun insertAndCoalesce(start: Int, end: Int) {
        var idx = 0
        while (idx < ranges.size && ranges[idx].endOffset < start) {
            idx++
        }
        var mergedStart = start
        var mergedEnd = end
        var mergeEndIdx = idx
        while (mergeEndIdx < ranges.size && ranges[mergeEndIdx].startOffset <= mergedEnd) {
            val existing = ranges[mergeEndIdx]
            if (existing.startOffset < mergedStart) mergedStart = existing.startOffset
            if (existing.endOffset > mergedEnd) mergedEnd = existing.endOffset
            mergeEndIdx++
        }
        val merged = ByteRange(mergedStart, mergedEnd)
        if (mergeEndIdx == idx) {
            ranges.add(idx, merged)
        } else {
            ranges[idx] = merged
            for (removeIdx in (mergeEndIdx - 1) downTo (idx + 1)) {
                ranges.removeAt(removeIdx)
            }
        }
    }

    internal companion object {
        fun readArenaRange(arena: DynamoLinearArena, byteOffset: Int, byteLength: Int): ByteArray {
            if (byteLength == 0) return ByteArray(0)
            val out = ByteArray(byteLength)
            var i = 0
            while (i + 4 <= byteLength) {
                val word = arena.readI32(byteOffset + i)
                out[i] = (word and 0xFF).toByte()
                out[i + 1] = ((word ushr 8) and 0xFF).toByte()
                out[i + 2] = ((word ushr 16) and 0xFF).toByte()
                out[i + 3] = ((word ushr 24) and 0xFF).toByte()
                i += 4
            }
            while (i < byteLength) {
                out[i] = arena.readU8(byteOffset + i).toByte()
                i++
            }
            return out
        }

        fun writeArenaRange(arena: DynamoLinearArena, byteOffset: Int, bytes: ByteArray) {
            val len = bytes.size
            var i = 0
            while (i + 4 <= len) {
                val word = (bytes[i].toInt() and 0xFF) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[i + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 3].toInt() and 0xFF) shl 24)
                arena.writeI32(byteOffset + i, word)
                i += 4
            }
            while (i < len) {
                arena.writeU8(byteOffset + i, bytes[i].toInt() and 0xFF)
                i++
            }
        }
    }
}
