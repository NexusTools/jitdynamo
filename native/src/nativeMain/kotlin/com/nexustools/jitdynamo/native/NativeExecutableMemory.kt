package com.nexustools.jitdynamo.native

import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.invoke
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * OS-backed W^X executable memory region holding compiled native machine code.
 *
 * Allocates writable pages, copies [machineCode], transitions pages to execute-read (or toggles
 * JIT write-protect on Apple Silicon), invalidates the instruction cache, drains in-flight calls
 * via an OS condition-variable guard (deferring re-entrant closes on the same thread) on [close],
 * and deterministically releases OS pages.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
class NativeExecutableMemory(machineCode: ByteArray) : AutoCloseable {
    val sizeBytes: Int = machineCode.size
    private val basePtr: COpaquePointer
    private val drainGuard = NativeCallDrainGuard()

    val isClosed: Boolean
        get() = drainGuard.isClosed

    val entryAddressLong: Long
        get() = if (drainGuard.isClosed) 0L else basePtr.toLong()

    init {
        require(machineCode.isNotEmpty()) { "Machine code buffer cannot be empty" }
        val ptr = osAllocWritablePages(sizeBytes)
        try {
            osSealExecutablePages(
                basePtr = ptr,
                offset = 0,
                code = machineCode,
                sizeBytes = sizeBytes,
                initialMapOrAlloc = true
            )
        } catch (t: Throwable) {
            osFreeExecutablePages(ptr, sizeBytes)
            throw t
        }
        basePtr = ptr
        activeRegionsCounter.fetchAndAdd(1)
        activeBytesCounter.fetchAndAdd(sizeBytes.toLong())
    }

    fun invoke0(): Long {
        drainGuard.enterFrame("NativeExecutableMemory has already been closed")
        return try {
            val fn = basePtr.reinterpret<CFunction<() -> Long>>()
            fn()
        } finally {
            drainGuard.exitFrame(::reclaimOsPages)
        }
    }

    fun invoke2(arg0: COpaquePointer?, arg1: COpaquePointer?): Long {
        drainGuard.enterFrame("NativeExecutableMemory has already been closed")
        return try {
            val fn = basePtr.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Long>>()
            fn(arg0, arg1)
        } finally {
            drainGuard.exitFrame(::reclaimOsPages)
        }
    }

    override fun close() {
        drainGuard.close(onReclaim = ::reclaimOsPages)
    }

    private fun reclaimOsPages() {
        osFreeExecutablePages(basePtr, sizeBytes)
        activeRegionsCounter.fetchAndAdd(-1)
        activeBytesCounter.fetchAndAdd(-sizeBytes.toLong())
    }

    companion object {
        internal val activeRegionsCounter = AtomicInt(0)
        internal val activeBytesCounter = AtomicLong(0L)

        val activeRegionCount: Int
            get() = activeRegionsCounter.load()

        val activeAllocatedBytes: Long
            get() = activeBytesCounter.load()
    }
}
