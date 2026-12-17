package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.spi.DynamoException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.invoke
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Module-scoped W^X code slab bump-allocating 16-byte-aligned executable slices across
 * OS-backed W^X chunks, reducing syscall/page overhead while tracking global region/byte counters.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
internal class NativeCodeSlab(
    private val initialCapacityBytes: Int = 65536
) : AutoCloseable {

    internal class Slice(
        val ptr: COpaquePointer,
        val sizeBytes: Int
    ) {
        val entryAddressLong: Long
            get() = ptr.toLong()

        fun invoke2(arg0: COpaquePointer?, arg1: COpaquePointer?): Long {
            val fn = ptr.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Long>>()
            return fn(arg0, arg1)
        }
    }

    private class Chunk(
        val basePtr: COpaquePointer,
        val capacityBytes: Int,
        var usedBytes: Int = 0,
        var sealed: Boolean = false
    )

    private val lock = NativeConditionLock()
    private val chunks = ArrayList<Chunk>()
    private var closed: Boolean = false

    fun allocateSliceDeferred(machineCode: ByteArray): Slice {
        require(machineCode.isNotEmpty()) { "Machine code buffer cannot be empty" }
        return lock.withLock {
            if (closed) throw DynamoException(null, "NativeCodeSlab has been closed")
            val last = chunks.lastOrNull()
            val chunk = if (last != null && !last.sealed && alignUp16(last.usedBytes) + machineCode.size <= last.capacityBytes) {
                last
            } else {
                if (last != null && !last.sealed) {
                    sealChunk(last)
                }
                val capacity = maxOf(initialCapacityBytes, alignUpPage(machineCode.size))
                allocateChunk(capacity)
            }
            val offset = alignUp16(chunk.usedBytes)
            osWriteUnsealedPages(chunk.basePtr, offset, machineCode)
            chunk.usedBytes = offset + machineCode.size
            val slicePtr = (chunk.basePtr.reinterpret<ByteVar>() + offset)
                ?: throw DynamoException(null, "Failed to compute slice pointer in NativeCodeSlab")
            Slice(slicePtr, machineCode.size)
        }
    }

    fun sealPendingChunks() {
        lock.withLock {
            if (closed) return
            for (chunk in chunks) {
                if (!chunk.sealed) {
                    sealChunk(chunk)
                }
            }
        }
    }

    fun allocateAndSealSlice(machineCode: ByteArray): Slice {
        require(machineCode.isNotEmpty()) { "Machine code buffer cannot be empty" }
        return lock.withLock {
            if (closed) throw DynamoException(null, "NativeCodeSlab has been closed")
            val last = chunks.lastOrNull()
            if (last != null && !last.sealed) {
                val offset = alignUp16(last.usedBytes)
                if (offset + machineCode.size <= last.capacityBytes) {
                    osWriteUnsealedPages(last.basePtr, offset, machineCode)
                    last.usedBytes = offset + machineCode.size
                    sealChunk(last)
                    val slicePtr = (last.basePtr.reinterpret<ByteVar>() + offset)
                        ?: throw DynamoException(null, "Failed to compute slice pointer in NativeCodeSlab")
                    return@withLock Slice(slicePtr, machineCode.size)
                }
                sealChunk(last)
            }
            if (last != null && last.sealed && osSupportsConcurrentSliceAppend) {
                val offset = alignUp16(last.usedBytes)
                if (offset + machineCode.size <= last.capacityBytes) {
                    osSealExecutablePages(
                        basePtr = last.basePtr,
                        offset = offset,
                        code = machineCode,
                        sizeBytes = machineCode.size,
                        initialMapOrAlloc = false
                    )
                    last.usedBytes = offset + machineCode.size
                    val slicePtr = (last.basePtr.reinterpret<ByteVar>() + offset)
                        ?: throw DynamoException(null, "Failed to compute slice pointer in NativeCodeSlab")
                    return@withLock Slice(slicePtr, machineCode.size)
                }
            }
            val capacity = if (osSupportsConcurrentSliceAppend) {
                maxOf(initialCapacityBytes, alignUpPage(machineCode.size))
            } else {
                alignUpPage(machineCode.size)
            }
            val newChunk = allocateChunk(capacity)
            try {
                osSealExecutablePages(
                    basePtr = newChunk.basePtr,
                    offset = 0,
                    code = machineCode,
                    sizeBytes = newChunk.capacityBytes,
                    initialMapOrAlloc = true
                )
                newChunk.usedBytes = machineCode.size
                newChunk.sealed = true
            } catch (t: Throwable) {
                chunks.remove(newChunk)
                freeChunk(newChunk)
                throw t
            }
            Slice(newChunk.basePtr, machineCode.size)
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            for (chunk in chunks) {
                freeChunk(chunk)
            }
            chunks.clear()
        }
        lock.close()
    }

    private fun allocateChunk(capacityBytes: Int): Chunk {
        val ptr = osAllocWritablePages(capacityBytes)
        val chunk = Chunk(ptr, capacityBytes)
        chunks.add(chunk)
        NativeExecutableMemory.activeRegionsCounter.fetchAndAdd(1)
        NativeExecutableMemory.activeBytesCounter.fetchAndAdd(capacityBytes.toLong())
        return chunk
    }

    private fun sealChunk(chunk: Chunk) {
        osSealExecutablePages(
            basePtr = chunk.basePtr,
            offset = 0,
            code = EMPTY_CODE,
            sizeBytes = chunk.capacityBytes,
            initialMapOrAlloc = true
        )
        chunk.sealed = true
    }

    private fun freeChunk(chunk: Chunk) {
        osFreeExecutablePages(chunk.basePtr, chunk.capacityBytes)
        NativeExecutableMemory.activeRegionsCounter.fetchAndAdd(-1)
        NativeExecutableMemory.activeBytesCounter.fetchAndAdd(-chunk.capacityBytes.toLong())
    }

    private fun alignUp16(value: Int): Int = (value + 15) and -16

    private fun alignUpPage(value: Int): Int = ((value + 4095) / 4096) * 4096

    private companion object {
        val EMPTY_CODE = ByteArray(0)
    }
}
