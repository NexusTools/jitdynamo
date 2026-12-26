package com.nexustools.jitdynamo.wasm

internal expect class WkBootstrapHostHandle

internal data class WkBootstrapProbeResult(
    val status: String,
    val supportsSimd: Boolean,
    val supportsWorker: Boolean,
    val detail: String
)

internal data class WkBootstrapBatchResult(
    val returnCode: Int,
    val outputSlices: List<WasmHostTransport.DirtySlice>
)

internal expect object WkBootstrapTestHost {
    fun createHost(simulateLockdown: Boolean = false): WkBootstrapHostHandle

    fun probeAvailability(host: WkBootstrapHostHandle): WkBootstrapProbeResult

    suspend fun instantiateModule(
        host: WkBootstrapHostHandle,
        moduleId: String,
        wasmBytes: ByteArray,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    )

    fun uploadSlice(host: WkBootstrapHostHandle, moduleId: String, byteOffset: Int, bytes: ByteArray)

    fun downloadSlice(host: WkBootstrapHostHandle, moduleId: String, byteOffset: Int, byteLength: Int): ByteArray

    fun runBatch(
        host: WkBootstrapHostHandle,
        moduleId: String,
        exportName: String,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<WasmHostTransport.DirtySlice>,
        outOffset: Int,
        outLength: Int
    ): WkBootstrapBatchResult

    fun seedPools(host: WkBootstrapHostHandle, moduleId: String, poolsJson: String)

    suspend fun invokeExportAsync(
        host: WkBootstrapHostHandle,
        moduleId: String,
        exportName: String,
        args: List<Any?> = emptyList(),
        fuelLimit: Long = Long.MAX_VALUE,
        syscallHandler: WasmHostSyscallHandler? = null
    ): Any?

    fun disposeModule(host: WkBootstrapHostHandle, moduleId: String): Boolean

    fun activeModuleCount(host: WkBootstrapHostHandle): Int
}
