package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.coroutines.cancellation.CancellationException

private class SyntheticFatalError(message: String) : Error(message)

@JestSuite
val dynamoInterpreterLaneASuite = jestSuite("DynamoInterpreterLaneATest") {
    it("runsCustomPassesEvenAtO0AndUsesCustomIntrinsicRegistry") {
        val observed = mutableListOf<String>()
        val pass = object : DynamoIrOptimizationPass {
            override val id: String = "interp.o0.custom"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.FINAL_CLEANUP
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                observed.add(module.name)
                return module
            }
        }
        val registry = DynamoPureIntrinsicRegistry.DEFAULT.withIntrinsic("custom.triple", isPure = true) { _, args ->
            val v = (args[0] as? Long)?.times(3L)
            if (v != null) DynamoConstantEvalResult.Value(v) else DynamoConstantEvalResult.Leave
        }
        val fn = DynamoIrBuilder("id_fn", "id_fn", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64).apply {
            createBlock("entry")
            val rX = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            ret(rX)
        }.build().copy(isExported = true)

        val mod = DynamoModule("o0_mod", functions = listOf(fn), exports = listOf("id_fn"))
        val interpreter = DynamoInterpreter(
            hooks = DynamoDefaultRuntimeHooks(),
            optimizationLevel = DynamoOptimizationLevel.O0,
            intrinsicRegistry = registry,
            customPasses = listOf(pass)
        )
        val compiled = interpreter.compileModule(mod)
        expect(observed).toEqual(listOf("o0_mod"))
        expect(compiled.invokeFunction("id_fn", arrayOf(42L))).toBe(42L)
        expect(interpreter.intrinsicRegistry.evaluate("custom.triple", listOf(7L))).toEqual(DynamoConstantEvalResult.Value(21L))
        interpreter.close()
    }

    it("rethrowsCancellationExceptionAndFatalErrorBypassingGuestCatchAndFinally") {
        var enteredCatchOrFinally = false
        val throwingHooks = object : DynamoDefaultRuntimeHooks() {
            override fun callDirect(functionName: String, args: Array<Any?>): Any? = when (functionName) {
                "host.cancel" -> throw CancellationException("cancelled")
                "host.fatal" -> throw SyntheticFatalError("oom_sim")
                "host.mark_finally" -> {
                    enteredCatchOrFinally = true
                    null
                }
                else -> super.callDirect(functionName, args)
            }
        }
        val interpreter = DynamoInterpreter(hooks = throwingHooks, optimizationLevel = DynamoOptimizationLevel.O0)

        fun buildProtectedCall(targetHostFn: String, name: String): DynamoFunctionDecl {
            val b = DynamoIrBuilder(name, returnType = DynamoType.I64)
            val rOut = b.allocReg(DynamoType.I64)
            val rErr = b.allocReg(DynamoType.Dynamic)
            val bTry = b.createBlock("try")
            val bCatch = b.createBlock("catch")
            val bFin = b.createBlock("finally")

            b.switchToBlock(bTry)
            b.callDirect(rOut, targetHostFn)
            b.ret(rOut)

            b.switchToBlock(bCatch)
            b.catchException(rErr)
            b.callDirect(-1, "host.mark_finally")
            b.constI64(rOut, -1L)
            b.ret(rOut)

            b.switchToBlock(bFin)
            b.callDirect(-1, "host.mark_finally")
            b.retVoid()

            b.addTryRegion(bTry, bTry, bCatch, catchReg = rErr, finallyBlock = bFin)
            return b.build()
        }

        val cancelFn = buildProtectedCall("host.cancel", "call_cancel")
        expect { interpreter.execute(cancelFn) }.toThrow(CancellationException::class)
        expect(enteredCatchOrFinally).toBe(false)

        val fatalFn = buildProtectedCall("host.fatal", "call_fatal")
        expect { interpreter.execute(fatalFn) }.toThrow(SyntheticFatalError::class)
        expect(enteredCatchOrFinally).toBe(false)
    }

    it("executesBinarySearchedSwitchTableAndEvictsOrClosesModulesCleanly") {
        val swFn = DynamoIrBuilder("sw_unsorted", "sw_unsorted", listOf(DynamoParamDecl("k", DynamoType.I64)), DynamoType.I64).apply {
            val rK = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bA = createBlock("caseA")
            val bB = createBlock("caseB")
            val bC = createBlock("caseC")
            val bDef = createBlock("def")

            switchToBlock(bEntry)
            loadParam(rK, 0)
            switchTable(rK, longArrayOf(300L, -5L, 42L, 300L), intArrayOf(bA, bB, bC, bDef), bDef)

            switchToBlock(bA)
            constI64(rOut, 1001L)
            ret(rOut)

            switchToBlock(bB)
            constI64(rOut, 2002L)
            ret(rOut)

            switchToBlock(bC)
            constI64(rOut, 3003L)
            ret(rOut)

            switchToBlock(bDef)
            constI64(rOut, -99L)
            ret(rOut)
        }.build().copy(isExported = true)

        val interpreter = DynamoInterpreter(hooks = DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0)
        val compiledMod = interpreter.compileModule(DynamoModule("evictable_mod", functions = listOf(swFn), exports = listOf("sw_unsorted")))
        val fnHandle = compiledMod.getFunction("sw_unsorted") as DynamoInterpretedFunction

        expect(compiledMod.invokeFunction("sw_unsorted", arrayOf(-5L))).toBe(2002L)
        expect(compiledMod.invokeFunction("sw_unsorted", arrayOf(42L))).toBe(3003L)
        // First duplicate key (300L -> bA) wins, matching sequential scan semantics.
        expect(compiledMod.invokeFunction("sw_unsorted", arrayOf(300L))).toBe(1001L)
        expect(compiledMod.invokeFunction("sw_unsorted", arrayOf(999L))).toBe(-99L)
        expect(fnHandle.pooledFrameCount).toBe(1)
        expect(interpreter.findCompiledFunction("sw_unsorted")).toBe(fnHandle)

        expect(interpreter.evictModule("evictable_mod")).toBe(true)
        expect(interpreter.evictModule("evictable_mod")).toBe(false)
        expect(interpreter.findCompiledFunction("sw_unsorted")).toBeNull()
        expect(fnHandle.pooledFrameCount).toBe(0)

        interpreter.close()
        expect(interpreter.stackTrace.depth()).toBe(0)
    }

    it("recordsPromotionFailuresAndCapturesFormattedStackTracesDuringReentrantCalls") {
        val capturedTraces = mutableListOf<List<String>>()
        lateinit var interpreter: DynamoInterpreter
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun callDirect(functionName: String, args: Array<Any?>): Any? {
                if (functionName == "host.trace") {
                    capturedTraces.add(interpreter.currentStackTrace())
                    return interpreter.captureStackTrace().size.toLong()
                }
                return super.callDirect(functionName, args)
            }
        }
        val recordedFailures = mutableListOf<String>()
        interpreter = DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = DynamoTieringPolicy(
                invocationThreshold = 2,
                onPromotionFailure = { fnName, _ -> recordedFailures.add(fnName) }
            ),
            onTierPromotionRequested = { throw IllegalStateException("jit compiler unavailable") },
            optimizationLevel = DynamoOptimizationLevel.O0
        )

        val leaf = DynamoIrBuilder("trace_leaf", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            callDirect(r, "host.trace", line = 22)
            ret(r)
        }.build().copy(isExported = true)
        val caller = DynamoIrBuilder("trace_caller", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            callDirect(r, "trace_leaf", line = 11)
            ret(r)
        }.build().copy(isExported = true)

        val mod = interpreter.compileModule(DynamoModule("trace_mod", functions = listOf(leaf, caller), exports = listOf("trace_leaf", "trace_caller")))
        expect(mod.invokeFunction("trace_caller")).toBe(2L)
        expect(mod.invokeFunction("trace_caller")).toBe(2L)
        expect(mod.invokeFunction("trace_caller")).toBe(2L)

        expect(recordedFailures.contains("trace_caller")).toBe(true)
        expect(recordedFailures.contains("trace_leaf")).toBe(true)
        expect(interpreter.stats.promotionFailures).toBe(2L)
        expect(capturedTraces.isNotEmpty()).toBe(true)
        expect(capturedTraces[0].size).toBe(2)
        expect(interpreter.currentStackTrace().isEmpty()).toBe(true)
        interpreter.close()
    }
}
