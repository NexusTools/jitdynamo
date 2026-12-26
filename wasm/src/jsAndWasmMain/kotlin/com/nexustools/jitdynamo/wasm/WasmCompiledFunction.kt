package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.CompiledFunctionMeta
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.WasmRegKind

/**
 * Executable handle for a single [DynamoFunctionDecl] compiled into a WebAssembly export.
 */
class WasmCompiledFunction internal constructor(
    internal val meta: CompiledFunctionMeta,
    internal val ownerModule: WasmCompiledModule,
    internal val context: WasmExecutionContext
) : DynamoCompiledFunction {
    override val declaration: DynamoFunctionDecl
        get() = meta.declaration

    override val tier: DynamoExecutionTier = DynamoExecutionTier.WASM_JIT

    private var invocationCountVal: Long = 0L
    override val invocationCount: Long
        get() = invocationCountVal

    override val backEdgeCount: Long
        get() = 0L

    override val icSlots: List<DynamoPolymorphicIC> =
        declaration.icSlotNames.map { DynamoPolymorphicIC(it) }

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? =
        invokeWithCaptures(args, receiver, emptyArray())

    internal fun invokeWithCaptures(
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        if (ownerModule.isClosed) {
            throw DynamoException(this, "WasmCompiledModule '${ownerModule.declaration.name}' has been closed")
        }
        val inst = ownerModule.instanceHandle
            ?: throw DynamoException(this, "WasmCompiledModule '${ownerModule.declaration.name}' has no active instance")

        invocationCountVal++
        context.stats.recordInvocation(DynamoExecutionTier.WASM_JIT)

        var arenaArg: DynamoLinearArena? = null
        var arenaHandle = 0
        val paramKinds = meta.paramKinds
        val marshaled = Array<Any?>(paramKinds.size) { i ->
            val raw = if (i < args.size) args[i] else null
            if (raw is DynamoLinearArena && arenaArg == null) {
                arenaArg = raw
            }
            when (paramKinds[i]) {
                WasmRegKind.I32 -> when (declaration.params[i].type) {
                    DynamoType.Bool -> if (DynamoValueCodec.toBoolean(raw)) 1 else 0
                    else -> DynamoValueCodec.toInt(raw)
                }
                WasmRegKind.I64 -> DynamoValueCodec.toLong(raw)
                WasmRegKind.F32 -> DynamoValueCodec.toDouble(raw).toFloat()
                WasmRegKind.F64 -> DynamoValueCodec.toDouble(raw)
                WasmRegKind.REF -> {
                    val h = context.intern(raw)
                    if (raw is DynamoLinearArena && raw === arenaArg) {
                        arenaHandle = h
                    }
                    h
                }
            }
        }

        val prevArena = context.activeArena
        val activeArena = arenaArg
        if (activeArena != null) {
            context.linearMemory.syncFromArena(activeArena)
            context.activeArena = activeArena
            context.syncArenaState(activeArena.byteLength, arenaHandle)
        }

        context.pushFrame(receiver, captures)
        try {
            val rawResult = try {
                WasmPlatformBridge.callExport(
                    instance = inst,
                    exportName = meta.exportName,
                    paramKinds = paramKinds,
                    returnKind = meta.returnKind,
                    args = marshaled
                )
            } catch (trap: Throwable) {
                val limit = context.takePendingLimit() ?: throw trap
                throw limit
            }
            context.takePendingLimit()?.let { limit ->
                if (ownerModule.artifact.usesExcGlobals) {
                    WasmPlatformBridge.callExportVoidI32I32(inst, "__set_exc_state", 0, 0)
                }
                throw limit
            }
            context.checkAndRethrowPendingException()
            return unmarshalReturn(rawResult)
        } finally {
            context.popFrame()
            if (activeArena != null) {
                context.linearMemory.syncToArena(activeArena)
                context.activeArena = prevArena
                context.syncArenaState(prevArena?.byteLength ?: 0, 0)
            }
        }
    }

    private fun unmarshalReturn(raw: Any?): Any? {
        val retKind = meta.returnKind ?: return Unit
        return when (retKind) {
            WasmRegKind.I32 -> {
                val i = (raw as? Number)?.toInt() ?: 0
                when (declaration.returnType) {
                    DynamoType.Bool -> i != 0
                    DynamoType.I8 -> i.toByte()
                    DynamoType.U8 -> i and 0xFF
                    DynamoType.I16 -> i.toShort()
                    else -> i
                }
            }
            WasmRegKind.I64 -> (raw as? Long) ?: (raw as? Number)?.toLong() ?: 0L
            WasmRegKind.F32 -> (raw as? Float) ?: (raw as? Number)?.toFloat() ?: 0.0f
            WasmRegKind.F64 -> (raw as? Double) ?: (raw as? Number)?.toDouble() ?: 0.0
            WasmRegKind.REF -> context.getHandle((raw as? Number)?.toInt() ?: 0)
        }
    }
}
