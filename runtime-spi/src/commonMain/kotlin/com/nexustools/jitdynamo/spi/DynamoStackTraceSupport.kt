package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor

/**
 * Zero-allocation call-frame tracker backed by a pre-allocated buffer of [DynamoStackFrameEntry] slots.
 * Stack trace lines are lazily formatted only when [snapshot] is requested.
 */
class DynamoStackTraceSupport(initialCapacity: Int = 64) {
    private var entries: Array<DynamoStackFrameEntry> = Array(initialCapacity.coerceAtLeast(8)) {
        DynamoStackFrameEntry()
    }
    private var size: Int = 0

    fun pushFrame(
        descriptor: DynamoStackFrameDescriptor?,
        fallbackName: String,
        line: Int = -1
    ) {
        if (size == entries.size) {
            val grown = Array(entries.size * 2) { idx ->
                if (idx < entries.size) entries[idx] else DynamoStackFrameEntry()
            }
            entries = grown
        }
        entries[size].set(descriptor, fallbackName, line)
        size++
    }

    fun popFrame() {
        if (size > 0) {
            size--
            entries[size].clear()
        }
    }

    fun updateTopLine(line: Int) {
        if (size > 0 && line >= 0) {
            entries[size - 1].line = line
        }
    }

    fun depth(): Int = size

    fun truncate(depth: Int) {
        val target = depth.coerceAtLeast(0)
        while (size > target) {
            popFrame()
        }
    }

    fun clear() {
        truncate(0)
    }

    /**
     * Materializes the active call stack ordered from innermost (most recent) frame to outermost.
     */
    fun snapshot(): List<DynamoStackTraceLine> {
        if (size == 0) return emptyList()
        return List(size) { offset ->
            entries[size - 1 - offset].toStackTraceLine()
        }
    }
}
