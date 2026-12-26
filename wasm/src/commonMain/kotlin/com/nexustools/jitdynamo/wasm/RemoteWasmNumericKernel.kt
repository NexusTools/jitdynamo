package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel

/**
 * Unboxed numeric kernel handle targeting a remote WebAssembly module (such as an out-of-process
 * `WKWebView` WebContent host) with dirty-slice synchronization and batched step execution.
 * Automatically delegates to Tier 0 interpreter fallback when Lockdown Mode or crash-loop
 * degradation is active.
 */
class RemoteWasmNumericKernel internal constructor(
    internal val meta: WasmModuleArtifact.CompiledFunctionMeta,
    private val module: RemoteWasmCompiledModule
) : DynamoNumericKernel {
    override val name: String
        get() = meta.declaration.name

    override fun invokeArena(
        arena: DynamoLinearArena,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double
    ): Int {
        module.checkOpenAndHealthy()
        val interp = module.interpreterModuleOrNull()
        if (interp != null) {
            val kernel = interp.resolveNumericKernel(meta.id)
                ?: throw DynamoException(meta.id, "Interpreter fallback kernel '${meta.name}' not found")
            return kernel.invokeArena(arena, iArg0, iArg1, fArg0)
        }
        throw DynamoException(
            this,
            "RemoteWasmNumericKernel '$name' is active on remote WASM_JIT tier and cannot run " +
                "synchronously on invokeArena(); call invokeArenaAsync() or invokeArenaBatchAsync()"
        )
    }

    suspend fun invokeArenaAsync(
        arena: DynamoLinearArena,
        iArg0: Int = 0,
        iArg1: Int = 0,
        fArg0: Double = 0.0
    ): Int = invokeArenaBatchAsync(
        arena = arena,
        steps = 1,
        iArg0 = iArg0,
        iArg1 = iArg1,
        fArg0 = fArg0,
        dirtiedInputOffset = 0,
        dirtiedInputLength = arena.byteLength,
        outputOffset = 0,
        outputLength = arena.byteLength
    )

    suspend fun invokeArenaBatchAsync(
        arena: DynamoLinearArena,
        steps: Int,
        iArg0: Int = 0,
        iArg1: Int = 0,
        fArg0: Double = 0.0,
        dirtiedInputOffset: Int = 0,
        dirtiedInputLength: Int = arena.byteLength,
        outputOffset: Int = 0,
        outputLength: Int = arena.byteLength
    ): Int {
        require(steps >= 0) { "steps must be >= 0 (was $steps)" }
        require(dirtiedInputOffset >= 0) { "dirtiedInputOffset must be >= 0 (was $dirtiedInputOffset)" }
        require(dirtiedInputLength >= 0) { "dirtiedInputLength must be >= 0 (was $dirtiedInputLength)" }
        require(outputOffset >= 0) { "outputOffset must be >= 0 (was $outputOffset)" }
        require(outputLength >= 0) { "outputLength must be >= 0 (was $outputLength)" }

        module.checkOpenAndHealthy()
        val interp = module.interpreterModuleOrNull()
        if (interp != null) {
            return invokeInterpreterBatch(interp, arena, steps, iArg0, iArg1, fArg0)
        }

        module.recoverIfNeeded()
        val afterRecoveryInterp = module.interpreterModuleOrNull()
        if (afterRecoveryInterp != null) {
            return invokeInterpreterBatch(afterRecoveryInterp, arena, steps, iArg0, iArg1, fArg0)
        }

        val arenaLen = arena.byteLength
        val clampedInOff = dirtiedInputOffset.coerceAtMost(arenaLen)
        val clampedInLen = dirtiedInputLength.coerceAtMost(arenaLen - clampedInOff)
        val clampedOutOff = outputOffset.coerceAtMost(arenaLen)
        val clampedOutLen = outputLength.coerceAtMost(arenaLen - clampedOutOff)

        val needsInitialSync = module.needsInitialArenaSync(arena)
        val inputSlices = if (needsInitialSync && clampedInOff == 0 && clampedInLen == arenaLen) {
            val fullBytes = WasmArenaDirtyTracker.readArenaRange(arena, 0, arenaLen)
            module.markArenaSynced(arena)
            module.recordFullSnapshot(fullBytes, arenaLen)
            if (fullBytes.isNotEmpty()) {
                listOf(WasmHostTransport.DirtySlice(0, fullBytes))
            } else {
                emptyList()
            }
        } else {
            if (needsInitialSync) {
                val fullBytes = WasmArenaDirtyTracker.readArenaRange(arena, 0, arenaLen)
                if (fullBytes.isNotEmpty()) {
                    module.transport.uploadArenaSlice(module.moduleKey, 0, fullBytes)
                }
                module.markArenaSynced(arena)
                module.recordFullSnapshot(fullBytes, arenaLen)
            }
            if (!needsInitialSync && clampedInLen > 0) {
                val sliceBytes = WasmArenaDirtyTracker.readArenaRange(arena, clampedInOff, clampedInLen)
                val slice = WasmHostTransport.DirtySlice(clampedInOff, sliceBytes)
                module.recordUploadedSlices(arena, listOf(slice))
                listOf(slice)
            } else {
                emptyList()
            }
        }

        return executeRemoteBatch(arena, steps, iArg0, iArg1, fArg0, inputSlices, clampedOutOff, clampedOutLen)
    }

    suspend fun invokeArenaBatchAsync(
        arena: DynamoLinearArena,
        steps: Int,
        dirtyTracker: WasmArenaDirtyTracker,
        iArg0: Int = 0,
        iArg1: Int = 0,
        fArg0: Double = 0.0,
        outputOffset: Int = 0,
        outputLength: Int = arena.byteLength
    ): Int {
        require(steps >= 0) { "steps must be >= 0 (was $steps)" }
        require(outputOffset >= 0) { "outputOffset must be >= 0 (was $outputOffset)" }
        require(outputLength >= 0) { "outputLength must be >= 0 (was $outputLength)" }

        module.checkOpenAndHealthy()
        val interp = module.interpreterModuleOrNull()
        if (interp != null) {
            dirtyTracker.reset()
            return invokeInterpreterBatch(interp, arena, steps, iArg0, iArg1, fArg0)
        }

        module.recoverIfNeeded()
        val afterRecoveryInterp = module.interpreterModuleOrNull()
        if (afterRecoveryInterp != null) {
            dirtyTracker.reset()
            return invokeInterpreterBatch(afterRecoveryInterp, arena, steps, iArg0, iArg1, fArg0)
        }

        val arenaLen = arena.byteLength
        val clampedOutOff = outputOffset.coerceAtMost(arenaLen)
        val clampedOutLen = outputLength.coerceAtMost(arenaLen - clampedOutOff)

        val inputSlices: List<WasmHostTransport.DirtySlice>
        if (module.needsInitialArenaSync(arena)) {
            dirtyTracker.reset()
            val fullBytes = WasmArenaDirtyTracker.readArenaRange(arena, 0, arenaLen)
            if (fullBytes.isNotEmpty()) {
                module.transport.uploadArenaSlice(module.moduleKey, 0, fullBytes)
            }
            module.markArenaSynced(arena)
            module.recordFullSnapshot(fullBytes, arenaLen)
            inputSlices = emptyList()
        } else {
            val drained = dirtyTracker.drainSlices(arena)
            if (drained.isNotEmpty()) {
                module.recordUploadedSlices(arena, drained)
            }
            inputSlices = drained
        }

        return executeRemoteBatch(arena, steps, iArg0, iArg1, fArg0, inputSlices, clampedOutOff, clampedOutLen)
    }

    private suspend fun executeRemoteBatch(
        arena: DynamoLinearArena,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<WasmHostTransport.DirtySlice>,
        outputOffset: Int,
        outputLength: Int
    ): Int {
        val result = module.transport.invokeExportBatch(
            moduleId = module.moduleKey,
            exportName = meta.exportName,
            steps = steps,
            iArg0 = iArg0,
            iArg1 = iArg1,
            fArg0 = fArg0,
            inputSlices = inputSlices,
            outputRangeOffset = outputOffset,
            outputRangeLength = outputLength
        )
        for (slice in result.outputSlices) {
            if (slice.bytes.isNotEmpty()) {
                WasmArenaDirtyTracker.writeArenaRange(arena, slice.byteOffset, slice.bytes)
            }
        }
        module.recordOutputSlices(result.outputSlices)
        repeat(steps) {
            module.stats.recordInvocation(DynamoExecutionTier.WASM_JIT)
        }
        return result.returnCode
    }

    private fun invokeInterpreterBatch(
        interp: com.nexustools.jitdynamo.interpreter.DynamoInterpretedModule,
        arena: DynamoLinearArena,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double
    ): Int {
        val kernel = interp.resolveNumericKernel(meta.id)
            ?: throw DynamoException(meta.id, "Interpreter fallback kernel '${meta.name}' not found")
        var rc = 0
        for (step in 0 until steps) {
            rc = kernel.invokeArena(arena, iArg0, iArg1, fArg0)
        }
        return rc
    }
}
