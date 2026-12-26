package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoLinearArena

/**
 * Wraps a WebAssembly `WebAssembly.Memory` instance with a growth-epoch `ArrayBuffer`
 * detachment guard (`if (cachedBuffer !== memory.buffer) refreshViews()`) and bidirectional
 * synchronization with [DynamoLinearArena].
 */
class WasmLinearMemory(
    initialPages: Int = 1,
    val maximumPages: Int? = 1024
) : AutoCloseable {
    init {
        require(initialPages >= 1) { "initialPages must be >= 1 (was $initialPages)" }
        if (maximumPages != null) {
            require(maximumPages >= initialPages) {
                "maximumPages ($maximumPages) must be >= initialPages ($initialPages)"
            }
        }
    }

    internal val handle: WasmMemoryHandle = WasmPlatformBridge.createMemory(initialPages, maximumPages)
    private var cachedBuffer: WasmBufferHandle = WasmPlatformBridge.memoryBuffer(handle)
    private var cachedViews: WasmMemoryViews = WasmPlatformBridge.createMemoryViews(cachedBuffer)

    var growthEpoch: Int = 0
        private set

    var isClosed: Boolean = false
        private set

    val byteLength: Int
        get() {
            ensureViewsCurrent()
            return WasmPlatformBridge.viewsByteLength(cachedViews)
        }

    val pageCount: Int
        get() = byteLength ushr 16

    /**
     * Verifies that the cached `ArrayBuffer` still matches `memory.buffer`; if a `memory.grow`
     * detached the previous buffer, refreshes the `Uint8Array` and `DataView` views and
     * increments [growthEpoch]. Returns `true` if views were refreshed.
     */
    fun ensureViewsCurrent(): Boolean {
        checkOpen()
        val liveBuffer = WasmPlatformBridge.memoryBuffer(handle)
        if (!WasmPlatformBridge.isSameBuffer(liveBuffer, cachedBuffer)) {
            refreshViews(liveBuffer)
            return true
        }
        return false
    }

    fun growPages(deltaPages: Int): Int {
        checkOpen()
        require(deltaPages >= 0) { "deltaPages must be >= 0 (was $deltaPages)" }
        val previousPages = WasmPlatformBridge.growMemory(handle, deltaPages)
        if (previousPages < 0) {
            throw DynamoException(this, "WebAssembly.Memory.grow($deltaPages) failed")
        }
        ensureViewsCurrent()
        return previousPages
    }

    fun ensureByteCapacity(minBytes: Int) {
        checkOpen()
        require(minBytes >= 0) { "minBytes must be >= 0 (was $minBytes)" }
        val currentBytes = byteLength
        if (minBytes <= currentBytes) return
        val neededPages = (minBytes + PAGE_SIZE - 1) ushr 16
        val currentPages = currentBytes ushr 16
        val delta = neededPages - currentPages
        if (delta > 0) {
            growPages(delta)
        }
    }

    fun readU8(byteOffset: Int): Int {
        checkBounds(byteOffset, 1)
        return WasmPlatformBridge.readU8(cachedViews, byteOffset)
    }

    fun writeU8(byteOffset: Int, value: Int) {
        checkBounds(byteOffset, 1)
        WasmPlatformBridge.writeU8(cachedViews, byteOffset, value)
    }

    fun readI32(byteOffset: Int): Int {
        checkBounds(byteOffset, 4)
        return WasmPlatformBridge.readI32(cachedViews, byteOffset)
    }

    fun writeI32(byteOffset: Int, value: Int) {
        checkBounds(byteOffset, 4)
        WasmPlatformBridge.writeI32(cachedViews, byteOffset, value)
    }

    fun readI64(byteOffset: Int): Long {
        checkBounds(byteOffset, 8)
        return WasmPlatformBridge.readI64(cachedViews, byteOffset)
    }

    fun writeI64(byteOffset: Int, value: Long) {
        checkBounds(byteOffset, 8)
        WasmPlatformBridge.writeI64(cachedViews, byteOffset, value)
    }

    fun readF64(byteOffset: Int): Double {
        checkBounds(byteOffset, 8)
        return WasmPlatformBridge.readF64(cachedViews, byteOffset)
    }

    fun writeF64(byteOffset: Int, value: Double) {
        checkBounds(byteOffset, 8)
        WasmPlatformBridge.writeF64(cachedViews, byteOffset, value)
    }

    fun syncFromArena(arena: DynamoLinearArena) {
        checkOpen()
        val len = arena.byteLength
        ensureByteCapacity(len)
        ensureViewsCurrent()
        val views = cachedViews
        var off = 0
        while (off + 4 <= len) {
            WasmPlatformBridge.writeI32(views, off, arena.readI32(off))
            off += 4
        }
        while (off < len) {
            WasmPlatformBridge.writeU8(views, off, arena.readU8(off))
            off++
        }
    }

    fun syncToArena(arena: DynamoLinearArena, byteCount: Int = arena.byteLength) {
        checkOpen()
        val len = minOf(byteCount, arena.byteLength)
        ensureViewsCurrent()
        val views = cachedViews
        var off = 0
        while (off + 4 <= len) {
            arena.writeI32(off, WasmPlatformBridge.readI32(views, off))
            off += 4
        }
        while (off < len) {
            arena.writeU8(off, WasmPlatformBridge.readU8(views, off))
            off++
        }
    }

    override fun close() {
        isClosed = true
    }

    private fun refreshViews(liveBuffer: WasmBufferHandle) {
        cachedBuffer = liveBuffer
        cachedViews = WasmPlatformBridge.createMemoryViews(liveBuffer)
        growthEpoch++
    }

    private fun checkOpen() {
        if (isClosed) {
            throw DynamoException(this, "WasmLinearMemory has been closed")
        }
    }

    private fun checkBounds(byteOffset: Int, width: Int) {
        val len = byteLength
        if (byteOffset < 0 || width < 0 || byteOffset > len - width) {
            throw IndexOutOfBoundsException(
                "WasmLinearMemory access out of bounds: offset=$byteOffset, width=$width, byteLength=$len"
            )
        }
    }

    companion object {
        const val PAGE_SIZE: Int = 65536
    }
}
