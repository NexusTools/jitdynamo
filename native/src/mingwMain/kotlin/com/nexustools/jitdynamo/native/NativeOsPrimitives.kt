@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, ExperimentalNativeApi::class)

package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.spi.DynamoException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.posix.memcpy
import platform.windows.CONDITION_VARIABLE
import platform.windows.CRITICAL_SECTION
import platform.windows.DWORDVar
import platform.windows.DeleteCriticalSection
import platform.windows.EnterCriticalSection
import platform.windows.FlushInstructionCache
import platform.windows.GetCurrentProcess
import platform.windows.GetCurrentThreadId
import platform.windows.GetLastError
import platform.windows.INFINITE
import platform.windows.InitializeConditionVariable
import platform.windows.InitializeCriticalSection
import platform.windows.LeaveCriticalSection
import platform.windows.MEM_COMMIT
import platform.windows.MEM_RELEASE
import platform.windows.MEM_RESERVE
import platform.windows.PAGE_EXECUTE_READ
import platform.windows.PAGE_READWRITE
import platform.windows.SleepConditionVariableCS
import platform.windows.VirtualAlloc
import platform.windows.VirtualFree
import platform.windows.VirtualProtect
import platform.windows.WakeAllConditionVariable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

private class Win32CondLockResource(
    val cs: CPointer<CRITICAL_SECTION>,
    val cond: CPointer<CONDITION_VARIABLE>
) {
    private val disposed = AtomicInt(0)

    fun dispose() {
        if (!disposed.compareAndSet(0, 1)) return
        DeleteCriticalSection(cs)
        nativeHeap.free(cond)
        nativeHeap.free(cs)
    }
}

private fun allocWin32CondLockResource(): Win32CondLockResource {
    val cs = nativeHeap.alloc<CRITICAL_SECTION>()
    InitializeCriticalSection(cs.ptr)
    val cond = nativeHeap.alloc<CONDITION_VARIABLE>()
    InitializeConditionVariable(cond.ptr)
    return Win32CondLockResource(cs.ptr, cond.ptr)
}

internal actual class NativeConditionLock actual constructor() : AutoCloseable {
    private val resource = allocWin32CondLockResource()

    @Suppress("unused")
    private val cleaner = createCleaner(resource) { it.dispose() }

    actual fun lock() {
        EnterCriticalSection(resource.cs)
    }

    actual fun unlock() {
        LeaveCriticalSection(resource.cs)
    }

    actual fun wait() {
        SleepConditionVariableCS(resource.cond, resource.cs, INFINITE)
    }

    actual fun signalAll() {
        WakeAllConditionVariable(resource.cond)
    }

    actual inline fun <T> withLock(block: () -> T): T {
        lock()
        return try {
            block()
        } finally {
            unlock()
        }
    }

    actual override fun close() {
        resource.dispose()
    }
}

internal actual val osSupportsConcurrentSliceAppend: Boolean = false

internal actual fun osAllocWritablePages(sizeBytes: Int): COpaquePointer {
    val allocSize = sizeBytes.toULong()
    return VirtualAlloc(
        lpAddress = null,
        dwSize = allocSize,
        flAllocationType = (MEM_COMMIT or MEM_RESERVE).toUInt(),
        flProtect = PAGE_READWRITE.toUInt()
    ) ?: throw DynamoException(null, "VirtualAlloc failed with Win32 error ${GetLastError()}")
}

internal actual fun osWriteUnsealedPages(basePtr: COpaquePointer, offset: Int, code: ByteArray) {
    if (code.isEmpty()) return
    val dest = basePtr.reinterpret<ByteVar>() + offset
    code.usePinned { pinned ->
        memcpy(dest, pinned.addressOf(0), code.size.convert())
    }
}

internal actual fun osSealExecutablePages(
    basePtr: COpaquePointer,
    offset: Int,
    code: ByteArray,
    sizeBytes: Int,
    initialMapOrAlloc: Boolean
) {
    osWriteUnsealedPages(basePtr, offset, code)
    if (initialMapOrAlloc) {
        val allocSize = sizeBytes.toULong()
        memScoped {
            val oldProtect = alloc<DWORDVar>()
            val ok = VirtualProtect(
                lpAddress = basePtr,
                dwSize = allocSize,
                flNewProtect = PAGE_EXECUTE_READ.toUInt(),
                lpflOldProtect = oldProtect.ptr
            )
            if (ok == 0) {
                throw DynamoException(
                    null,
                    "VirtualProtect(PAGE_EXECUTE_READ) failed with Win32 error ${GetLastError()}"
                )
            }
        }
        FlushInstructionCache(GetCurrentProcess(), basePtr, allocSize)
    }
}

internal actual fun osFreeExecutablePages(basePtr: COpaquePointer, sizeBytes: Int) {
    VirtualFree(basePtr, 0uL, MEM_RELEASE.toUInt())
}

internal actual fun osCurrentThreadId(): Long = GetCurrentThreadId().toLong()
