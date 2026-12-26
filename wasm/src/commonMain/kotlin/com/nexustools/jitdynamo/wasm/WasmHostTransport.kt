package com.nexustools.jitdynamo.wasm

/**
 * Asynchronous host transport bridging a compiled [WasmModuleArtifact] and linear arena slices
 * to an out-of-process or remote WebAssembly execution host (such as iOS/iPadOS `WKWebView`).
 */
interface WasmHostTransport : AutoCloseable {
    class DirtySlice(
        val byteOffset: Int,
        bytes: ByteArray
    ) {
        init {
            require(byteOffset >= 0) { "byteOffset must be >= 0 (was $byteOffset)" }
        }

        val bytes: ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DirtySlice) return false
            return byteOffset == other.byteOffset && bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = 31 * byteOffset + bytes.contentHashCode()

        override fun toString(): String = "DirtySlice(byteOffset=$byteOffset, byteLength=${bytes.size})"
    }

    data class BatchInvokeResult(
        val returnCode: Int,
        val outputSlices: List<DirtySlice>
    )

    suspend fun probeAvailability(): WkWebViewWasmAvailability

    suspend fun instantiateModule(
        moduleId: String,
        artifact: WasmModuleArtifact,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    )

    suspend fun uploadArenaSlice(moduleId: String, byteOffset: Int, bytes: ByteArray)

    suspend fun downloadArenaSlice(moduleId: String, byteOffset: Int, byteLength: Int): ByteArray

    suspend fun invokeExportBatch(
        moduleId: String,
        exportName: String,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<DirtySlice>,
        outputRangeOffset: Int,
        outputRangeLength: Int
    ): BatchInvokeResult

    suspend fun invokeExportAsync(
        moduleId: String,
        exportName: String,
        args: List<Any?> = emptyList(),
        fuelLimit: Long = Long.MAX_VALUE
    ): Any? {
        throw UnsupportedOperationException("invokeExportAsync not supported by this WasmHostTransport")
    }

    suspend fun disposeModule(moduleId: String)

    fun setProcessTerminatedListener(listener: (() -> Unit)?)

    fun setSyscallHandler(handler: WasmHostSyscallHandler?) {}
}
