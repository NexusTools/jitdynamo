package com.nexustools.jitdynamo.android

import com.nexustools.jitdynamo.spi.DynamoException
import java.nio.ByteBuffer

/**
 * Internal abstraction over the `jitdynamo_android` JNI bridge allowing deterministic
 * host testing of W^X sealing, direct-buffer addressing, and native invocation lifecycles.
 */
internal interface AndroidNativeBridgeOps {
    val isLoaded: Boolean

    fun abiName(): String

    fun pageSizeBytes(): Int

    fun probeWxCapability(): Int

    fun allocAndSealCode(code: ByteArray): Long

    fun freeCode(handlePtr: Long, byteLength: Int)

    fun directBufferAddress(buffer: ByteBuffer?): Long

    fun executeKernel(
        entryPtr: Long,
        directCallTablePtr: Long,
        fnMetaPtr: Long,
        arenaPtr: Long,
        arenaBytes: Int,
        argKindFlags: Int,
        paramValues: LongArray,
        hookBridge: Any?,
        maxFrameSlots: Int,
        loopFuel: Long = Long.MAX_VALUE,
        maxCallDepth: Int = 512
    ): LongArray
}

internal object AndroidNativeJitBridge : AndroidNativeBridgeOps {
    private val jniLoaded: Boolean = try {
        System.loadLibrary("jitdynamo_android")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    override val isLoaded: Boolean
        get() = jniLoaded

    override fun abiName(): String = if (jniLoaded) nativeAbiName() else ""

    override fun pageSizeBytes(): Int = if (jniLoaded) nativePageSize() else 0

    override fun probeWxCapability(): Int = if (jniLoaded) nativeProbeWxCapability() else -1

    override fun allocAndSealCode(code: ByteArray): Long {
        requireLoaded()
        return nativeAllocAndSealCode(code)
    }

    override fun freeCode(handlePtr: Long, byteLength: Int) {
        requireLoaded()
        nativeFreeCode(handlePtr, byteLength)
    }

    override fun directBufferAddress(buffer: ByteBuffer?): Long {
        requireLoaded()
        return nativeDirectBufferAddress(buffer)
    }

    override fun executeKernel(
        entryPtr: Long,
        directCallTablePtr: Long,
        fnMetaPtr: Long,
        arenaPtr: Long,
        arenaBytes: Int,
        argKindFlags: Int,
        paramValues: LongArray,
        hookBridge: Any?,
        maxFrameSlots: Int,
        loopFuel: Long,
        maxCallDepth: Int
    ): LongArray {
        requireLoaded()
        return nativeExecuteKernel(
            entryPtr = entryPtr,
            directCallTablePtr = directCallTablePtr,
            fnMetaPtr = fnMetaPtr,
            arenaPtr = arenaPtr,
            arenaBytes = arenaBytes,
            argKindFlags = argKindFlags,
            paramValues = paramValues,
            hookBridge = hookBridge,
            maxFrameSlots = maxFrameSlots,
            loopFuel = loopFuel,
            maxCallDepth = maxCallDepth
        )
    }

    private fun requireLoaded() {
        if (!jniLoaded) {
            throw DynamoException(null, "Native JNI library 'jitdynamo_android' is not loaded")
        }
    }

    @JvmStatic
    private external fun nativeAbiName(): String

    @JvmStatic
    private external fun nativePageSize(): Int

    @JvmStatic
    private external fun nativeProbeWxCapability(): Int

    @JvmStatic
    private external fun nativeAllocAndSealCode(code: ByteArray): Long

    @JvmStatic
    private external fun nativeFreeCode(handlePtr: Long, byteLength: Int)

    @JvmStatic
    private external fun nativeDirectBufferAddress(directBuffer: ByteBuffer?): Long

    @JvmStatic
    private external fun nativeExecuteKernel(
        entryPtr: Long,
        directCallTablePtr: Long,
        fnMetaPtr: Long,
        arenaPtr: Long,
        arenaBytes: Int,
        argKindFlags: Int,
        paramValues: LongArray,
        hookBridge: Any?,
        maxFrameSlots: Int,
        loopFuel: Long,
        maxCallDepth: Int
    ): LongArray
}
