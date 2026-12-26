package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.WasmRegKind

internal expect class WasmMemoryHandle
internal expect class WasmBufferHandle
internal expect class WasmMemoryViews
internal expect class WasmInstanceHandle

internal expect object WasmPlatformBridge {
    fun createMemory(initialPages: Int, maximumPages: Int?): WasmMemoryHandle
    fun memoryBuffer(memory: WasmMemoryHandle): WasmBufferHandle
    fun isSameBuffer(a: WasmBufferHandle, b: WasmBufferHandle): Boolean
    fun growMemory(memory: WasmMemoryHandle, deltaPages: Int): Int
    fun createMemoryViews(buffer: WasmBufferHandle): WasmMemoryViews
    fun viewsByteLength(views: WasmMemoryViews): Int
    fun readU8(views: WasmMemoryViews, byteOffset: Int): Int
    fun writeU8(views: WasmMemoryViews, byteOffset: Int, value: Int)
    fun readI32(views: WasmMemoryViews, byteOffset: Int): Int
    fun writeI32(views: WasmMemoryViews, byteOffset: Int, value: Int)
    fun readI64(views: WasmMemoryViews, byteOffset: Int): Long
    fun writeI64(views: WasmMemoryViews, byteOffset: Int, value: Long)
    fun readF64(views: WasmMemoryViews, byteOffset: Int): Double
    fun writeF64(views: WasmMemoryViews, byteOffset: Int, value: Double)
    fun instantiateSync(
        wasmBytes: ByteArray,
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): WasmInstanceHandle
    suspend fun instantiateAsync(
        wasmBytes: ByteArray,
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): WasmInstanceHandle
    fun callExport(
        instance: WasmInstanceHandle,
        exportName: String,
        paramKinds: List<WasmRegKind>,
        returnKind: WasmRegKind?,
        args: Array<Any?>
    ): Any?
    fun callExportArena(
        instance: WasmInstanceHandle,
        exportName: String,
        paramKinds: List<WasmRegKind>,
        passArenaParam: Boolean,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double
    ): Int
    fun callExportI32Void0(instance: WasmInstanceHandle, exportName: String): Int
    fun callExportVoidI32I32(instance: WasmInstanceHandle, exportName: String, a: Int, b: Int)
    fun callExportVoidI64(instance: WasmInstanceHandle, exportName: String, value: Long)
    fun disposeInstance(instance: WasmInstanceHandle)
}
