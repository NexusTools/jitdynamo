package com.nexustools.jitdynamo.native

import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import platform.posix.memcpy
import platform.windows.DWORDVar
import platform.windows.FlushInstructionCache
import platform.windows.GetCurrentProcess
import platform.windows.GetLastError
import platform.windows.MEM_COMMIT
import platform.windows.MEM_RELEASE
import platform.windows.MEM_RESERVE
import platform.windows.PAGE_EXECUTE_READ
import platform.windows.PAGE_READWRITE
import platform.windows.SwitchToThread
import platform.windows.VirtualAlloc
import platform.windows.VirtualFree
import platform.windows.VirtualProtect
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Windows W^X executable memory backed by VirtualAlloc / VirtualProtect / FlushInstructionCache / VirtualFree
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
        val allocSize = sizeBytes.toULong()
        val ptr = VirtualAlloc(
            lpAddress = null,
            dwSize = allocSize,
            flAllocationType = (MEM_COMMIT or MEM_RESERVE).toUInt(),
            flProtect = PAGE_READWRITE.toUInt()
        ) ?: error("VirtualAlloc failed with Win32 error ${GetLastError()}")

        try {
            machineCode.usePinned { pinned ->
                memcpy(ptr, pinned.addressOf(0), allocSize.convert())
            }
            memScoped {
                val oldProtect = alloc<DWORDVar>()
                val ok = VirtualProtect(
                    lpAddress = ptr,
                    dwSize = allocSize,
                    flNewProtect = PAGE_EXECUTE_READ.toUInt(),
                    lpflOldProtect = oldProtect.ptr
                )
                if (ok == 0) {
                    error("VirtualProtect(PAGE_EXECUTE_READ) failed with Win32 error ${GetLastError()}")
                }
            }
            FlushInstructionCache(GetCurrentProcess(), ptr, allocSize)
        } catch (t: Throwable) {
            VirtualFree(ptr, 0uL, MEM_RELEASE.toUInt())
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
            SwitchToThread()
        }
        VirtualFree(basePtr, 0uL, MEM_RELEASE.toUInt())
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
    SwitchToThread()
}
