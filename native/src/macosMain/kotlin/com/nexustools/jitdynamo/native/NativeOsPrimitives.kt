@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, ExperimentalNativeApi::class)

package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.spi.DynamoException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.invoke
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import platform.posix.MAP_ANON
import platform.posix.MAP_FAILED
import platform.posix.MAP_JIT
import platform.posix.MAP_PRIVATE
import platform.posix.PROT_EXEC
import platform.posix.PROT_READ
import platform.posix.PROT_WRITE
import platform.posix.RTLD_DEFAULT
import platform.posix.dlsym
import platform.posix.errno
import platform.posix.memcpy
import platform.posix.mmap
import platform.posix.mprotect
import platform.posix.munmap
import platform.posix.pthread_cond_broadcast
import platform.posix.pthread_cond_destroy
import platform.posix.pthread_cond_init
import platform.posix.pthread_cond_t
import platform.posix.pthread_cond_wait
import platform.posix.pthread_jit_write_protect_np
import platform.posix.pthread_mutex_destroy
import platform.posix.pthread_mutex_init
import platform.posix.pthread_mutex_lock
import platform.posix.pthread_mutex_t
import platform.posix.pthread_mutex_unlock
import platform.posix.pthread_self
import platform.posix.size_t
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.CpuArchitecture
import kotlin.native.Platform
import kotlin.native.ref.createCleaner

private class MacosCondLockResource(
    val mutex: CPointer<pthread_mutex_t>,
    val cond: CPointer<pthread_cond_t>
) {
    private val disposed = AtomicInt(0)

    fun dispose() {
        if (!disposed.compareAndSet(0, 1)) return
        pthread_cond_destroy(cond)
        pthread_mutex_destroy(mutex)
        nativeHeap.free(cond)
        nativeHeap.free(mutex)
    }
}

private fun allocMacosCondLockResource(): MacosCondLockResource {
    val mutex = nativeHeap.alloc<pthread_mutex_t>()
    if (pthread_mutex_init(mutex.ptr, null) != 0) {
        nativeHeap.free(mutex)
        throw DynamoException(null, "pthread_mutex_init failed")
    }
    val cond = nativeHeap.alloc<pthread_cond_t>()
    if (pthread_cond_init(cond.ptr, null) != 0) {
        nativeHeap.free(cond)
        pthread_mutex_destroy(mutex.ptr)
        nativeHeap.free(mutex)
        throw DynamoException(null, "pthread_cond_init failed")
    }
    return MacosCondLockResource(mutex.ptr, cond.ptr)
}

internal actual class NativeConditionLock actual constructor() : AutoCloseable {
    private val resource = allocMacosCondLockResource()

    @Suppress("unused")
    private val cleaner = createCleaner(resource) { it.dispose() }

    actual fun lock() {
        pthread_mutex_lock(resource.mutex)
    }

    actual fun unlock() {
        pthread_mutex_unlock(resource.mutex)
    }

    actual fun wait() {
        pthread_cond_wait(resource.cond, resource.mutex)
    }

    actual fun signalAll() {
        pthread_cond_broadcast(resource.cond)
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

private val isAppleArm64: Boolean = Platform.cpuArchitecture == CpuArchitecture.ARM64

private val cachedSysIcacheInvalidate: CPointer<CFunction<(COpaquePointer?, size_t) -> Unit>>? =
    dlsym(RTLD_DEFAULT, "sys_icache_invalidate")
        ?.reinterpret<CFunction<(COpaquePointer?, size_t) -> Unit>>()

private fun invalidateMacosICache(ptr: COpaquePointer, sizeBytes: Int) {
    val fn = cachedSysIcacheInvalidate
        ?: throw DynamoException(null, "Failed to resolve sys_icache_invalidate via dlsym")
    fn(ptr, sizeBytes.convert())
}

internal actual val osSupportsConcurrentSliceAppend: Boolean = isAppleArm64

internal actual fun osAllocWritablePages(sizeBytes: Int): COpaquePointer {
    val allocSize = sizeBytes.convert<size_t>()
    val ptr = if (isAppleArm64) {
        mmap(
            null,
            allocSize,
            PROT_READ or PROT_WRITE or PROT_EXEC,
            MAP_PRIVATE or MAP_ANON or MAP_JIT,
            -1,
            0L
        )
    } else {
        // Intel macOS enforces strict W^X without MAP_JIT: allocate RW first and mprotect to RX.
        mmap(
            null,
            allocSize,
            PROT_READ or PROT_WRITE,
            MAP_PRIVATE or MAP_ANON,
            -1,
            0L
        )
    }
    if (ptr == null || ptr == MAP_FAILED) {
        throw DynamoException(null, "mmap failed with errno $errno")
    }
    return ptr
}

internal actual fun osWriteUnsealedPages(basePtr: COpaquePointer, offset: Int, code: ByteArray) {
    if (code.isEmpty()) return
    val dest = basePtr.reinterpret<ByteVar>() + offset
    if (isAppleArm64) {
        pthread_jit_write_protect_np(0)
        try {
            code.usePinned { pinned ->
                memcpy(dest, pinned.addressOf(0), code.size.convert())
            }
        } finally {
            pthread_jit_write_protect_np(1)
        }
        invalidateMacosICache(dest!!, code.size)
    } else {
        code.usePinned { pinned ->
            memcpy(dest, pinned.addressOf(0), code.size.convert())
        }
    }
}

internal actual fun osSealExecutablePages(
    basePtr: COpaquePointer,
    offset: Int,
    code: ByteArray,
    sizeBytes: Int,
    initialMapOrAlloc: Boolean
) {
    if (isAppleArm64) {
        osWriteUnsealedPages(basePtr, offset, code)
    } else {
        osWriteUnsealedPages(basePtr, offset, code)
        if (initialMapOrAlloc) {
            if (mprotect(basePtr, sizeBytes.convert(), PROT_READ or PROT_EXEC) != 0) {
                throw DynamoException(null, "mprotect(PROT_READ|PROT_EXEC) failed with errno $errno")
            }
            invalidateMacosICache(basePtr, sizeBytes)
        }
    }
}

internal actual fun osFreeExecutablePages(basePtr: COpaquePointer, sizeBytes: Int) {
    munmap(basePtr, sizeBytes.convert())
}

internal actual fun osCurrentThreadId(): Long = pthread_self()?.rawValue?.toLong() ?: 0L
