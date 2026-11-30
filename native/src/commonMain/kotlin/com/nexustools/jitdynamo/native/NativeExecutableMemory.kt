package com.nexustools.jitdynamo.native

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * OS-backed W^X executable memory region holding compiled native machine code.
 *
 * Allocates writable pages, copies [machineCode], transitions pages to execute-read (or toggles
 * JIT write-protect on Apple Silicon), invalidates the instruction cache, drains in-flight calls
 * via an atomic refcount guard on [close], and deterministically releases OS pages.
 */
@OptIn(ExperimentalForeignApi::class)
expect class NativeExecutableMemory(machineCode: ByteArray) : AutoCloseable {
    val sizeBytes: Int
    val entryAddressLong: Long
    val isClosed: Boolean
    fun invoke0(): Long
    fun invoke2(arg0: COpaquePointer?, arg1: COpaquePointer?): Long
    override fun close()

    companion object {
        val activeRegionCount: Int
        val activeAllocatedBytes: Long
    }
}
