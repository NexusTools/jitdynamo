package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel

/**
 * Unboxed direct-invocation numerical kernel operating over a [DynamoLinearArena] backed by
 * [WasmLinearMemory] inside a compiled WebAssembly module.
 */
class WasmNumericKernel internal constructor(
    private val fn: WasmCompiledFunction
) : DynamoNumericKernel {
    override val name: String
        get() = fn.declaration.name

    private val passArenaParam: Boolean = run {
        val firstType = fn.declaration.params.firstOrNull()?.type
        firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
    }

    override fun invokeArena(
        arena: DynamoLinearArena,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double
    ): Int {
        val mod = fn.ownerModule
        if (mod.isClosed) {
            throw IllegalStateException("Module '${mod.declaration.name}' has been closed")
        }
        val inst = mod.instanceHandle
            ?: throw IllegalStateException("Module '${mod.declaration.name}' has been closed")

        val ctx = fn.context
        ctx.stats.recordInvocation(DynamoExecutionTier.WASM_JIT)
        ctx.linearMemory.syncFromArena(arena)

        val prevArena = ctx.activeArena
        ctx.activeArena = arena
        ctx.syncArenaState(arena.byteLength, 0)
        return try {
            val result = WasmPlatformBridge.callExportArena(
                instance = inst,
                exportName = fn.meta.exportName,
                paramKinds = fn.meta.paramKinds,
                passArenaParam = passArenaParam,
                iArg0 = iArg0,
                iArg1 = iArg1,
                fArg0 = fArg0
            )
            ctx.checkAndRethrowPendingException()
            result
        } finally {
            ctx.linearMemory.syncToArena(arena)
            ctx.activeArena = prevArena
            ctx.syncArenaState(prevArena?.byteLength ?: 0, 0)
        }
    }
}
