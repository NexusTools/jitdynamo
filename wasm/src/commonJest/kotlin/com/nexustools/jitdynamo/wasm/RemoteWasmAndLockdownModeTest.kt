package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.interpreter.DynamoInterpretedModule
import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class FakeRemoteWasmTransport(
    var nextAvailability: WkWebViewWasmAvailability = WkWebViewWasmAvailability(
        status = WkWebViewWasmAvailability.Status.AVAILABLE,
        supportsSimd = true,
        supportsWorker = true,
        detail = "Fake WKWebView WebAssembly host"
    )
) : WasmHostTransport {
    private class ResidentModuleState(
        val artifact: WasmModuleArtifact,
        val interpreter: DynamoInterpreter,
        val interpretedModule: DynamoInterpretedModule,
        var remoteArena: DynamoLinearArena
    )

    private val modules = LinkedHashMap<String, ResidentModuleState>()
    private var terminatedListener: (() -> Unit)? = null

    var probeCalls: Int = 0
        private set
    var instantiateCalls: Int = 0
        private set
    var disposeCalls: Int = 0
        private set
    val lastBatchInputSlices = ArrayList<WasmHostTransport.DirtySlice>()
    var lastBatchOutputOffset: Int = -1
        private set
    var lastBatchOutputLength: Int = -1
        private set
    var isClosed: Boolean = false
        private set

    override suspend fun probeAvailability(): WkWebViewWasmAvailability {
        probeCalls++
        return nextAvailability
    }

    override suspend fun instantiateModule(
        moduleId: String,
        artifact: WasmModuleArtifact,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    ) {
        instantiateCalls++
        modules.remove(moduleId)?.let { prev ->
            prev.interpretedModule.close()
            prev.interpreter.close()
            prev.remoteArena.close()
        }
        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val compiled = interp.compileModule(artifact.module)
        modules[moduleId] = ResidentModuleState(
            artifact = artifact,
            interpreter = interp,
            interpretedModule = compiled,
            remoteArena = DynamoLinearArena(maxOf(64, initialMemoryPages * 65536))
        )
    }

    override suspend fun uploadArenaSlice(moduleId: String, byteOffset: Int, bytes: ByteArray) {
        val state = modules[moduleId]
            ?: throw DynamoException(moduleId, "Fake remote module '$moduleId' not instantiated")
        val needed = byteOffset + bytes.size
        if (state.remoteArena.byteLength < needed) {
            state.remoteArena.grow(needed)
        }
        WasmArenaDirtyTracker.writeArenaRange(state.remoteArena, byteOffset, bytes)
    }

    override suspend fun downloadArenaSlice(moduleId: String, byteOffset: Int, byteLength: Int): ByteArray {
        val state = modules[moduleId]
            ?: throw DynamoException(moduleId, "Fake remote module '$moduleId' not instantiated")
        return WasmArenaDirtyTracker.readArenaRange(state.remoteArena, byteOffset, byteLength)
    }

    override suspend fun invokeExportBatch(
        moduleId: String,
        exportName: String,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<WasmHostTransport.DirtySlice>,
        outputRangeOffset: Int,
        outputRangeLength: Int
    ): WasmHostTransport.BatchInvokeResult {
        val state = modules[moduleId]
            ?: throw DynamoException(moduleId, "Fake remote module '$moduleId' not instantiated")
        lastBatchInputSlices.clear()
        lastBatchInputSlices.addAll(inputSlices)
        lastBatchOutputOffset = outputRangeOffset
        lastBatchOutputLength = outputRangeLength

        for (slice in inputSlices) {
            val needed = slice.byteOffset + slice.bytes.size
            if (state.remoteArena.byteLength < needed) {
                state.remoteArena.grow(needed)
            }
            WasmArenaDirtyTracker.writeArenaRange(state.remoteArena, slice.byteOffset, slice.bytes)
        }

        val meta = state.artifact.functions.firstOrNull { it.exportName == exportName }
            ?: throw DynamoException(exportName, "Export '$exportName' not found")
        val kernel = state.interpretedModule.resolveNumericKernel(meta.id)
            ?: throw DynamoException(meta.id, "Numeric kernel '${meta.name}' not found")

        var rc = 0
        for (step in 0 until steps) {
            rc = kernel.invokeArena(state.remoteArena, iArg0, iArg1, fArg0)
        }

        val outSlices = if (outputRangeLength > 0) {
            val bytes = WasmArenaDirtyTracker.readArenaRange(state.remoteArena, outputRangeOffset, outputRangeLength)
            listOf(WasmHostTransport.DirtySlice(outputRangeOffset, bytes))
        } else {
            emptyList()
        }
        return WasmHostTransport.BatchInvokeResult(rc, outSlices)
    }

    override suspend fun disposeModule(moduleId: String) {
        disposeCalls++
        modules.remove(moduleId)?.let { state ->
            state.interpretedModule.close()
            state.interpreter.close()
            state.remoteArena.close()
        }
    }

    override fun setProcessTerminatedListener(listener: (() -> Unit)?) {
        terminatedListener = listener
    }

    fun simulateProcessTermination() {
        for (state in modules.values) {
            state.interpretedModule.close()
            state.interpreter.close()
            state.remoteArena.close()
        }
        modules.clear()
        terminatedListener?.invoke()
    }

    fun residentModuleCount(): Int = modules.size

    override fun close() {
        isClosed = true
        for (state in modules.values) {
            state.interpretedModule.close()
            state.interpreter.close()
            state.remoteArena.close()
        }
        modules.clear()
    }
}

private fun buildRemoteKernelModule(name: String, sourceFile: String = "kernel.ts"): DynamoModule {
    // Accumulates arena[i] = arena[i] + scale for i in 0 until count, and returns sum_i (int)
    // Leaves bytes outside [0, count*8) untouched so stateful memory across crashes is verifiable.
    val accumFn = DynamoIrBuilder(
        id = "accum_step",
        params = listOf(
            DynamoParamDecl("count", DynamoType.I32),
            DynamoParamDecl("offset", DynamoType.I32),
            DynamoParamDecl("delta", DynamoType.F64)
        ),
        returnType = DynamoType.I32,
        effects = DynamoFunctionEffects(isNoThrow = true)
    ).apply {
        val rCount = allocReg(DynamoType.I32)
        val rOffset = allocReg(DynamoType.I32)
        val rDelta = allocReg(DynamoType.F64)
        val rI = allocReg(DynamoType.I32)
        val rOne = allocReg(DynamoType.I32)
        val rEight = allocReg(DynamoType.I32)
        val rCond = allocReg(DynamoType.Bool)
        val rByteOff = allocReg(DynamoType.I32)
        val rVal = allocReg(DynamoType.F64)
        val rUpdated = allocReg(DynamoType.F64)
        val rSum = allocReg(DynamoType.F64)
        val rOut = allocReg(DynamoType.I32)

        val bEntry = createBlock("entry")
        val bLoop = createBlock("loop")
        val bBody = createBlock("body")
        val bExit = createBlock("exit")

        switchToBlock(bEntry)
        loadParam(rCount, 0)
        loadParam(rOffset, 1)
        loadParam(rDelta, 2)
        constI32(rI, 0)
        constI32(rOne, 1)
        constI32(rEight, 8)
        constF64(rSum, 0.0)
        jump(bLoop)

        switchToBlock(bLoop)
        cmpI32(rCond, rI, rCount, DynamoCmpPredicate.LT)
        branchIfTrue(rCond, bBody, bExit)

        switchToBlock(bBody)
        mulI32(rByteOff, rI, rEight)
        addI32(rByteOff, rByteOff, rOffset)
        memLoadF64(rVal, rByteOff)
        addF64(rUpdated, rVal, rDelta)
        memStoreF64(rByteOff, rUpdated)
        addF64(rSum, rSum, rUpdated)
        addI32(rI, rI, rOne)
        jump(bLoop)

        switchToBlock(bExit)
        convF64ToI32(rOut, rSum)
        ret(rOut)
    }.build()

    val mod = DynamoModule(name, sourceFile = sourceFile, functions = listOf(accumFn))
    DynamoIrVerifier().verifyModule(mod)
    return mod
}

@JestSuite
val remoteWasmAndLockdownModeSuite = jestSuite("RemoteWasmAndLockdownModeTest") {
    it("coalescesDirtyArenaIntervalsAndExtractsExactSlices") {
        val tracker = WasmArenaDirtyTracker()
        expect(tracker.isEmpty).toBe(true)

        tracker.markDirty(0, 0)
        expect(tracker.isEmpty).toBe(true)

        tracker.markDirty(16, 8) // [16, 24)
        tracker.markDirty(0, 8)  // [0, 8)
        expect(tracker.rangeCount).toBe(2)

        // Adjacent bridge [8, 16) coalesces [0, 8) + [8, 16) + [16, 24) -> [0, 24)
        tracker.markDirty(8, 8)
        expect(tracker.rangeCount).toBe(1)
        expect(tracker.coalescedRanges()).toEqual(listOf(WasmArenaDirtyTracker.ByteRange(0, 24)))

        // Overlapping extension [20, 32) -> [0, 32)
        tracker.markDirty(20, 12)
        tracker.markDirty(40, 8)
        expect(tracker.rangeCount).toBe(2)
        expect(tracker.coalescedRanges()).toEqual(
            listOf(
                WasmArenaDirtyTracker.ByteRange(0, 32),
                WasmArenaDirtyTracker.ByteRange(40, 48)
            )
        )

        DynamoLinearArena(64).use { arena ->
            arena.writeF64At(0, 1.5)
            arena.writeF64At(3, 9.25)
            arena.writeF64At(5, -4.75)

            val slices = tracker.drainSlices(arena)
            expect(tracker.isEmpty).toBe(true)
            expect(slices.size).toBe(2)
            expect(slices[0].byteOffset).toBe(0)
            expect(slices[0].bytes.size).toBe(32)
            expect(slices[1].byteOffset).toBe(40)
            expect(slices[1].bytes.size).toBe(8)
        }
    }

    it("executesRemoteWasmBatchesWithDirtySliceSyncAndMatchesInterpreter") {
        val mod = buildRemoteKernelModule("remote_batch_mod")
        val transport = FakeRemoteWasmTransport()
        val stats = DynamoExecutionStats()
        val engine = RemoteWasmDynamoEngine(
            transport = transport,
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = true),
            stats = stats
        )

        val compiled = engine.compileModuleAsync(mod, DynamoDefaultRuntimeHooks(), moduleKey = "mod_batch")
        val refInterp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val refCompiled = refInterp.compileModule(mod)
        val refKernel = refCompiled.resolveNumericKernel("accum_step")!!

        val arenaRemote = DynamoLinearArena(64)
        val arenaRef = DynamoLinearArena(64)
        try {
            expect(engine.isLockdownModeFallback).toBe(false)
            expect(compiled.tier).toBe(DynamoExecutionTier.WASM_JIT)
            expect(transport.probeCalls).toBe(1)
            expect(transport.instantiateCalls).toBe(1)

            arenaRemote.copyFromDoubleArray(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 99.0))
            arenaRef.copyFromDoubleArray(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 99.0))

            val remoteKernel = compiled.resolveRemoteKernel("accum_step")!!
            expect { remoteKernel.invokeArena(arenaRemote, iArg0 = 4, iArg1 = 0, fArg0 = 0.5) }.toThrow(DynamoException::class)

            val rc1 = remoteKernel.invokeArenaAsync(arenaRemote, iArg0 = 4, iArg1 = 0, fArg0 = 0.5)
            val rcRef1 = refKernel.invokeArena(arenaRef, iArg0 = 4, iArg1 = 0, fArg0 = 0.5)
            expect(rc1).toBe(rcRef1)
            expect(arenaRemote.readF64At(0)).toBe(arenaRef.readF64At(0))
            expect(arenaRemote.readF64At(3)).toBe(arenaRef.readF64At(3))
            expect(arenaRemote.readF64At(4)).toBe(99.0)

            // Mutate only element 0 (bytes 0..8) and run a 10-step batch reading back only [0, 32)
            val tracker = WasmArenaDirtyTracker()
            arenaRemote.writeF64At(0, 10.0)
            arenaRef.writeF64At(0, 10.0)
            tracker.markDirty(0, 8)

            val rcBatch = remoteKernel.invokeArenaBatchAsync(
                arena = arenaRemote,
                steps = 10,
                dirtyTracker = tracker,
                iArg0 = 4,
                iArg1 = 0,
                fArg0 = 0.25,
                outputOffset = 0,
                outputLength = 32
            )
            var rcRefBatch = 0
            for (s in 0 until 10) {
                rcRefBatch = refKernel.invokeArena(arenaRef, iArg0 = 4, iArg1 = 0, fArg0 = 0.25)
            }
            expect(rcBatch).toBe(rcRefBatch)
            expect(transport.lastBatchInputSlices.size).toBe(1)
            expect(transport.lastBatchInputSlices[0].byteOffset).toBe(0)
            expect(transport.lastBatchInputSlices[0].bytes.size).toBe(8)
            expect(transport.lastBatchOutputOffset).toBe(0)
            expect(transport.lastBatchOutputLength).toBe(32)
            for (i in 0 until 4) {
                expect(arenaRemote.readF64At(i).toRawBits()).toBe(arenaRef.readF64At(i).toRawBits())
            }
            expect(stats.wasmInvocations).toBe(11L)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            arenaRemote.close()
            arenaRef.close()
            refCompiled.close()
            refInterp.close()
            compiled.closeAsync()
            engine.closeAsync()
        }
    }

    it("fallsBackToInterpreterInLockdownModeOrRejectsWhenFallbackDisabled") {
        val mod = buildRemoteKernelModule("lockdown_mod")
        val lockdownAvail = WkWebViewWasmAvailability(
            status = WkWebViewWasmAvailability.Status.UNAVAILABLE_LOCKDOWN_MODE,
            supportsSimd = false,
            supportsWorker = false,
            detail = "WebAssembly JIT disabled by Lockdown Mode"
        )

        // 1. allowInterpreterFallback = true
        val transportFallback = FakeRemoteWasmTransport(lockdownAvail)
        val statsFallback = DynamoExecutionStats()
        val engineFallback = RemoteWasmDynamoEngine(
            transport = transportFallback,
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = true),
            stats = statsFallback
        )
        val compiledFallback = engineFallback.compileModuleAsync(mod, DynamoDefaultRuntimeHooks())
        try {
            expect(engineFallback.isLockdownModeFallback).toBe(true)
            expect(engineFallback.activeTierReason.contains("Lockdown Mode")).toBe(true)
            expect(compiledFallback.tier).toBe(DynamoExecutionTier.INTERPRETER)
            expect(compiledFallback.isInterpreterFallback).toBe(true)
            expect(transportFallback.instantiateCalls).toBe(0)

            DynamoLinearArena(32).use { arena ->
                arena.copyFromDoubleArray(doubleArrayOf(1.0, 2.0, 3.0, 4.0))
                val kernel = compiledFallback.resolveRemoteKernel("accum_step")!!
                // Synchronous invokeArena works seamlessly when fallen back to interpreter
                val rcSync = kernel.invokeArena(arena, iArg0 = 4, iArg1 = 0, fArg0 = 1.0)
                expect(rcSync).toBe(14)
                val rcAsync = kernel.invokeArenaBatchAsync(arena, steps = 3, iArg0 = 4, iArg1 = 0, fArg0 = 1.0)
                expect(rcAsync).toBe(26)
                expect(statsFallback.wasmInvocations).toBe(0L)
                expect(statsFallback.interpreterInvocations).toBe(4L)
            }
        } finally {
            compiledFallback.closeAsync()
            engineFallback.closeAsync()
        }

        // 2. allowInterpreterFallback = false -> must throw DynamoException
        val transportStrict = FakeRemoteWasmTransport(lockdownAvail)
        val engineStrict = RemoteWasmDynamoEngine(
            transport = transportStrict,
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false)
        )
        var threwStrict = false
        try {
            engineStrict.compileModuleAsync(mod, DynamoDefaultRuntimeHooks())
        } catch (_: DynamoException) {
            threwStrict = true
        } finally {
            engineStrict.closeAsync()
        }
        expect(threwStrict).toBe(true)
    }

    it("recoversRemoteStateOnSingleProcessTerminationAndDegradesAfterCrashLoop") {
        val mod = buildRemoteKernelModule("crash_recovery_mod")
        val transport = FakeRemoteWasmTransport()
        val stats = DynamoExecutionStats()
        val engine = RemoteWasmDynamoEngine(
            transport = transport,
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = true),
            stats = stats,
            maxProcessRestartsInWindow = 2
        )

        val compiled = engine.compileModuleAsync(mod, DynamoDefaultRuntimeHooks(), moduleKey = "crash_mod")
        val kernel = compiled.resolveRemoteKernel("accum_step")!!
        val arena = DynamoLinearArena(64)
        try {
            arena.copyFromDoubleArray(doubleArrayOf(2.0, 4.0, 6.0, 8.0))
            val rc1 = kernel.invokeArenaAsync(arena, iArg0 = 4, iArg1 = 0, fArg0 = 1.0)
            expect(rc1).toBe(24) // [3, 5, 7, 9]
            expect(transport.instantiateCalls).toBe(1)

            // 1st WebContent termination: <= maxProcessRestartsInWindow (2) -> recovers and restores snapshot
            transport.simulateProcessTermination()
            expect(engine.processTerminationCount).toBe(1)
            expect(compiled.tier).toBe(DynamoExecutionTier.WASM_JIT)
            expect(compiled.recoveryCount).toBe(1)
            expect(transport.instantiateCalls).toBe(2)

            // Update only element 0 via dirtyTracker; elements 1..3 rely on snapshot restored during recovery!
            val tracker = WasmArenaDirtyTracker()
            arena.writeF64At(0, 10.0)
            tracker.markDirty(0, 8)
            val rc2 = kernel.invokeArenaBatchAsync(
                arena = arena,
                steps = 1,
                dirtyTracker = tracker,
                iArg0 = 4,
                iArg1 = 0,
                fArg0 = 2.0,
                outputOffset = 0,
                outputLength = 32
            )
            // [12, 7, 9, 11] -> sum = 39
            expect(rc2).toBe(39)
            expect(arena.readF64At(1)).toBe(7.0)
            expect(arena.readF64At(2)).toBe(9.0)
            expect(arena.readF64At(3)).toBe(11.0)

            // 2nd crash recovers; 3rd crash within window (> 2) triggers crash-loop degradation to interpreter
            transport.simulateProcessTermination()
            expect(compiled.tier).toBe(DynamoExecutionTier.WASM_JIT)
            expect(compiled.recoveryCount).toBe(2)

            transport.simulateProcessTermination()
            expect(engine.processTerminationCount).toBe(3)
            expect(compiled.tier).toBe(DynamoExecutionTier.INTERPRETER)
            expect(compiled.isInterpreterFallback).toBe(true)
            expect(engine.activeTierReason.contains("crash-loop")).toBe(true)

            val rcAfterDegrade = kernel.invokeArenaAsync(arena, iArg0 = 4, iArg1 = 0, fArg0 = 1.0)
            // [13, 8, 10, 12] -> sum = 43
            expect(rcAfterDegrade).toBe(43)
            expect(stats.interpreterInvocations > 0L).toBe(true)
        } finally {
            arena.close()
            compiled.closeAsync()
            engine.closeAsync()
        }

        // Verify crash-loop with allowInterpreterFallback = false marks remote modules failed
        val strictTransport = FakeRemoteWasmTransport()
        val strictEngine = RemoteWasmDynamoEngine(
            transport = strictTransport,
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            maxProcessRestartsInWindow = 2
        )
        val strictMod = strictEngine.compileModuleAsync(mod, DynamoDefaultRuntimeHooks(), moduleKey = "strict_crash")
        val strictKernel = strictMod.resolveRemoteKernel("accum_step")!!
        val strictArena = DynamoLinearArena(32)
        try {
            strictTransport.simulateProcessTermination()
            strictTransport.simulateProcessTermination()
            strictTransport.simulateProcessTermination()
            expect(strictMod.tier).toBe(DynamoExecutionTier.WASM_JIT)
            var failed = false
            try {
                strictKernel.invokeArenaAsync(strictArena, iArg0 = 4, iArg1 = 0, fArg0 = 1.0)
            } catch (_: DynamoException) {
                failed = true
            }
            expect(failed).toBe(true)
        } finally {
            strictArena.close()
            strictMod.closeAsync()
            strictEngine.closeAsync()
        }
    }

    it("evictsModulesInvalidatesFilesAndDisposesTransportDeterministically") {
        val m1 = buildRemoteKernelModule("evict_m1", sourceFile = "src/sim.ts")
        val m2 = buildRemoteKernelModule("evict_m2", sourceFile = "src/sim.ts")
        val transport = FakeRemoteWasmTransport()
        val engine = RemoteWasmDynamoEngine(transport = transport)

        val c1 = engine.compileModuleAsync(m1, DynamoDefaultRuntimeHooks(), moduleKey = "k1")
        val c2 = engine.compileModuleAsync(m2, DynamoDefaultRuntimeHooks(), moduleKey = "k2")
        expect(engine.activeModuleCount).toBe(2)
        expect(transport.residentModuleCount()).toBe(2)

        expect(engine.evictModuleAsync("k1")).toBe(true)
        expect(c1.isClosed).toBe(true)
        expect(engine.activeModuleCount).toBe(1)
        expect(transport.residentModuleCount()).toBe(1)

        expect(engine.invalidateFileAsync("src/sim.ts")).toBe(1)
        expect(c2.isClosed).toBe(true)
        expect(engine.activeModuleCount).toBe(0)
        expect(transport.residentModuleCount()).toBe(0)

        engine.closeAsync()
        expect(engine.isClosed).toBe(true)
        expect(transport.isClosed).toBe(true)
    }
}
