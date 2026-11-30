package com.nexustools.jitdynamo.native

import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import platform.posix.MAP_ANONYMOUS
import platform.posix.MAP_FAILED
import platform.posix.MAP_PRIVATE
import platform.posix.PROT_EXEC
import platform.posix.PROT_READ
import platform.posix.PROT_WRITE
import platform.posix.errno
import platform.posix.memcpy
import platform.posix.mmap
import platform.posix.mprotect
import platform.posix.munmap
import platform.posix.sched_yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Linux W^X executable memory backed by mmap / mprotect / instruction cache flush / munmap
 * with an atomic in-flight call guard that drains active executions before releasing pages.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
actual class NativeExecutableMemory actual constructor(machineCode: ByteArray) : AutoCloseable {
    actual val sizeBytes: Int = machineCode.size
    private val basePtr: COpaquePointer
    private val closedFlag = AtomicInt(0)
    private val inFlightCalls = AtomicInt(0)

    actual val isClosed: Boolean
        get() = closedFlag.load() != 0

    actual val entryAddressLong: Long
        get() = if (closedFlag.load() != 0) 0L else basePtr.toLong()

    init {
        require(machineCode.isNotEmpty()) { "Machine code buffer cannot be empty" }
        val allocSize = sizeBytes.convert<platform.posix.size_t>()
        val ptr = mmap(
            null,
            allocSize,
            PROT_READ or PROT_WRITE,
            MAP_PRIVATE or MAP_ANONYMOUS,
            -1,
            0L
        )
        if (ptr == null || ptr == MAP_FAILED) {
            error("mmap(PROT_READ|PROT_WRITE) failed with errno $errno")
        }

        try {
            machineCode.usePinned { pinned ->
                memcpy(ptr, pinned.addressOf(0), allocSize)
            }
            if (mprotect(ptr, allocSize, PROT_READ or PROT_EXEC) != 0) {
                error("mprotect(PROT_READ|PROT_EXEC) failed with errno $errno")
            }
            flushLinuxInstructionCache(ptr, sizeBytes)
        } catch (t: Throwable) {
            munmap(ptr, allocSize)
            throw t
        }

        basePtr = ptr
        activeRegionsCounter.fetchAndAdd(1)
        activeBytesCounter.fetchAndAdd(sizeBytes.toLong())
    }

    actual fun invoke0(): Long {
        check(closedFlag.load() == 0) { "NativeExecutableMemory has already been closed" }
        inFlightCalls.fetchAndAdd(1)
        if (closedFlag.load() != 0) {
            inFlightCalls.fetchAndAdd(-1)
            error("NativeExecutableMemory has already been closed")
        }
        return try {
            val fn = basePtr.reinterpret<CFunction<() -> Long>>()
            fn()
        } finally {
            inFlightCalls.fetchAndAdd(-1)
        }
    }

    actual fun invoke2(arg0: COpaquePointer?, arg1: COpaquePointer?): Long {
        check(closedFlag.load() == 0) { "NativeExecutableMemory has already been closed" }
        inFlightCalls.fetchAndAdd(1)
        if (closedFlag.load() != 0) {
            inFlightCalls.fetchAndAdd(-1)
            error("NativeExecutableMemory has already been closed")
        }
        return try {
            val fn = basePtr.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Long>>()
            fn(arg0, arg1)
        } finally {
            inFlightCalls.fetchAndAdd(-1)
        }
    }

    actual override fun close() {
        if (!closedFlag.compareAndSet(0, 1)) return
        while (inFlightCalls.load() > 0) {
            sched_yield()
        }
        munmap(basePtr, sizeBytes.convert())
        activeRegionsCounter.fetchAndAdd(-1)
        activeBytesCounter.fetchAndAdd(-sizeBytes.toLong())
    }

    actual companion object {
        private val activeRegionsCounter = AtomicInt(0)
        private val activeBytesCounter = AtomicLong(0L)

        actual val activeRegionCount: Int
            get() = activeRegionsCounter.load()

        actual val activeAllocatedBytes: Long
            get() = activeBytesCounter.load()
    }
}

internal actual fun yieldNativeThread() {
    sched_yield()
}
