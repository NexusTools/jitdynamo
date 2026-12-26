package com.nexustools.jitdynamo.wasm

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
import kotlin.math.abs

@JestSuite
val wasmRuntimeExecutionSuite = jestSuite("WasmRuntimeExecutionTest") {
    val verifier = DynamoIrVerifier()

    it("executesLoopsRecursionMultiExitAndIrreducibleCfgsWithZeroInterpreterFallback") {
        val fibFn = DynamoIrBuilder(
            id = "fib",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32,
            effects = DynamoFunctionEffects(isPure = true, isNoThrow = true)
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rTwo = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rNm1 = allocReg(DynamoType.I32)
            val rNm2 = allocReg(DynamoType.I32)
            val rF1 = allocReg(DynamoType.I32)
            val rF2 = allocReg(DynamoType.I32)
            val rSum = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bBase = createBlock("base")
            val bRec = createBlock("rec")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI32(rOne, 1)
            constI32(rTwo, 2)
            cmpI32(rCond, rN, rTwo, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBase, bRec)

            switchToBlock(bBase)
            ret(rN)

            switchToBlock(bRec)
            subI32(rNm1, rN, rOne)
            subI32(rNm2, rN, rTwo)
            callDirect(rF1, "fib", intArrayOf(rNm1))
            callDirect(rF2, "fib", intArrayOf(rNm2))
            addI32(rSum, rF1, rF2)
            ret(rSum)
        }.build()

        val multiExitFn = DynamoIrBuilder(
            id = "multi_exit",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rThree = allocReg(DynamoType.I32)
            val rHundred = allocReg(DynamoType.I32)
            val rCond1 = allocReg(DynamoType.Bool)
            val rCond2 = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bHeader = createBlock("header")
            val bBody = createBlock("body")
            val bStep = createBlock("step")
            val bExitA = createBlock("exitA")
            val bExitB = createBlock("exitB")
            val bMerge = createBlock("merge")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI32(rI, 0)
            constI32(rOne, 1)
            constI32(rThree, 3)
            constI32(rHundred, 100)
            jump(bHeader)

            switchToBlock(bHeader)
            cmpI32(rCond1, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond1, bBody, bExitA)

            switchToBlock(bBody)
            cmpI32(rCond2, rI, rThree, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond2, bExitB, bStep)

            switchToBlock(bStep)
            addI32(rI, rI, rOne)
            jump(bHeader)

            switchToBlock(bExitA)
            move(rOut, rI)
            jump(bMerge)

            switchToBlock(bExitB)
            addI32(rOut, rI, rHundred)
            jump(bMerge)

            switchToBlock(bMerge)
            ret(rOut)
        }.build()

        val irrFn = DynamoIrBuilder(
            id = "irreducible",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool)),
            returnType = DynamoType.I32
        ).apply {
            val rFlag = allocReg(DynamoType.Bool)
            val rAcc = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rTwo = allocReg(DynamoType.I32)
            val rLimit = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)

            val bEntry = createBlock("entry")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rFlag, 0)
            constI32(rAcc, 0)
            constI32(rOne, 1)
            constI32(rTwo, 2)
            constI32(rLimit, 5)
            branchIfTrue(rFlag, b1, b2)

            switchToBlock(b1)
            addI32(rAcc, rAcc, rOne)
            cmpI32(rCond, rAcc, rLimit, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, b2, bExit)

            switchToBlock(b2)
            addI32(rAcc, rAcc, rTwo)
            jump(b1)

            switchToBlock(bExit)
            ret(rAcc)
        }.build()

        val module = DynamoModule("control_flow", functions = listOf(fibFn, multiExitFn, irrFn))
        verifier.verifyModule(module)

        val stats = DynamoExecutionStats()
        val policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false)
        val engine = WasmDynamoEngine(policy = policy, stats = stats, optimizationLevel = DynamoOptimizationLevel.O3)
        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val compiled = engine.compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            expect(compiled.tier).toBe(DynamoExecutionTier.WASM_JIT)
            expect(compiled.invokeFunction("fib", arrayOf(10))).toBe(55)
            expect(compiled.invokeFunction("multi_exit", arrayOf(2))).toBe(2)
            expect(compiled.invokeFunction("multi_exit", arrayOf(6))).toBe(103)
            expect(compiled.invokeFunction("irreducible", arrayOf(true))).toBe(interp.execute(irrFn, arrayOf(true)))
            expect(compiled.invokeFunction("irreducible", arrayOf(false))).toBe(interp.execute(irrFn, arrayOf(false)))

            expect(stats.wasmInvocations > 0L).toBe(true)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            compiled.close()
            engine.close()
        }
    }

    it("supportsAsyncInstantiationAndTryCatchExceptionPropagation") {
        val tryFn = DynamoIrBuilder(
            id = "try_catch_fn",
            params = listOf(DynamoParamDecl("shouldThrow", DynamoType.Bool)),
            returnType = DynamoType.I32
        ).apply {
            val rFlag = allocReg(DynamoType.Bool)
            val rErr = allocReg(DynamoType.Dynamic)
            val rMsg = allocReg(DynamoType.Str)
            val rRes = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bThrow = createBlock("doThrow")
            val bOk = createBlock("ok")
            val bCatch = createBlock("catch")

            switchToBlock(bEntry)
            loadParam(rFlag, 0)
            branchIfTrue(rFlag, bThrow, bOk)

            switchToBlock(bThrow)
            constStr(rMsg, "boom")
            throwEx(rMsg)

            switchToBlock(bOk)
            constI32(rRes, 42)
            ret(rRes)

            switchToBlock(bCatch)
            catchException(rErr)
            constI32(rRes, -7)
            ret(rRes)

            addTryRegion(bEntry, bOk, bCatch, catchReg = rErr)
        }.build()

        val uncaughtFn = DynamoIrBuilder(
            id = "uncaught_fn",
            returnType = DynamoType.I32
        ).apply {
            val rMsg = allocReg(DynamoType.Str)
            createBlock("entry")
            constStr(rMsg, "fatal_guest")
            throwEx(rMsg)
        }.build()

        val module = DynamoModule("async_try_mod", functions = listOf(tryFn, uncaughtFn))
        verifier.verifyModule(module)

        val stats = DynamoExecutionStats()
        val engine = WasmDynamoEngine(
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            stats = stats
        )
        val compiled = engine.compileModuleAsync(module, DynamoDefaultRuntimeHooks())
        try {
            expect(compiled.invokeFunction("try_catch_fn", arrayOf(false))).toBe(42)
            expect(compiled.invokeFunction("try_catch_fn", arrayOf(true))).toBe(-7)
            expect { compiled.invokeFunction("uncaught_fn") }.toThrow(DynamoException::class)
            expect(stats.wasmInvocations).toBe(3L)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            compiled.close()
            engine.close()
        }
    }

    it("executesLinearArenaMemoryOpsNumericKernelsAndBufferDetachmentGuard") {
        val saxpyFn = DynamoIrBuilder(
            id = "saxpy_sum",
            params = listOf(
                DynamoParamDecl("count", DynamoType.I32),
                DynamoParamDecl("offset", DynamoType.I32),
                DynamoParamDecl("scale", DynamoType.F64)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rCount = allocReg(DynamoType.I32)
            val rOffset = allocReg(DynamoType.I32)
            val rScale = allocReg(DynamoType.F64)
            val rLen = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rEight = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rByteOff = allocReg(DynamoType.I32)
            val rVal = allocReg(DynamoType.F64)
            val rScaled = allocReg(DynamoType.F64)
            val rSum = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rCount, 0)
            loadParam(rOffset, 1)
            loadParam(rScale, 2)
            memLen(rLen)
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
            mulF64(rScaled, rVal, rScale)
            memStoreF64(rByteOff, rScaled)
            addF64(rSum, rSum, rScaled)
            addI32(rI, rI, rOne)
            jump(bLoop)

            switchToBlock(bExit)
            convF64ToI32(rOut, rSum)
            addI32(rOut, rOut, rLen)
            ret(rOut)
        }.build()

        val memCopyFillFn = DynamoIrBuilder(
            id = "mem_ops_kernel",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val r0 = allocReg(DynamoType.I32)
            val r4 = allocReg(DynamoType.I32)
            val r8 = allocReg(DynamoType.I32)
            val r16 = allocReg(DynamoType.I32)
            val rByte = allocReg(DynamoType.I32)
            val rU8 = allocReg(DynamoType.I32)
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rI64Loaded = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I32)

            loadParam(rN, 0)
            constI32(r0, 0)
            constI32(r4, 4)
            constI32(r8, 8)
            constI32(r16, 16)
            constI32(rByte, 0x5A)
            memFill(r0, r4, valueReg = rByte)
            memCopy(r4, r0, r4)
            memLoadU8(rU8, r4)
            memStoreU8(r8, rN)
            memLoadI32(rI32, r4)
            convI32ToI64(rI64, rI32)
            memStoreI64(r16, rI64)
            memLoadI64(rI64Loaded, r16)
            convI64ToI32(rOut, rI64Loaded)
            addI32(rOut, rOut, rU8)
            ret(rOut)
        }.build()

        val arrayHandleFn = DynamoIrBuilder(
            id = "raw_array_mem",
            params = listOf(DynamoParamDecl("arr", DynamoType.Dynamic), DynamoParamDecl("idx", DynamoType.I32)),
            returnType = DynamoType.F64
        ).apply {
            val rArr = allocReg(DynamoType.Dynamic)
            val rIdx = allocReg(DynamoType.I32)
            val rVal = allocReg(DynamoType.F64)
            val rTwo = allocReg(DynamoType.F64)
            val rRes = allocReg(DynamoType.F64)
            loadParam(rArr, 0)
            loadParam(rIdx, 1)
            memLoadF64(rVal, rIdx, baseReg = rArr)
            constF64(rTwo, 2.0)
            mulF64(rRes, rVal, rTwo)
            memStoreF64(rIdx, rRes, baseReg = rArr)
            ret(rRes)
        }.build()

        val module = DynamoModule("arena_mod", functions = listOf(saxpyFn, memCopyFillFn, arrayHandleFn))
        verifier.verifyModule(module)

        val stats = DynamoExecutionStats()
        val engine = WasmDynamoEngine(
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            stats = stats
        )
        val compiled = engine.compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            val saxpy = compiled.resolveNumericKernel("saxpy_sum")!!
            DynamoLinearArena(64).use { arena ->
                arena.copyFromDoubleArray(doubleArrayOf(1.0, 2.0, 3.0, 4.0))
                val res = saxpy.invokeArena(arena, iArg0 = 4, iArg1 = 0, fArg0 = 2.0)
                expect(res).toBe(84)
                expect(arena.readF64At(2)).toBe(6.0)
                expect(arena.readF64At(3)).toBe(8.0)

                // Growth beyond 1 WASM page (64 KiB) triggers ArrayBuffer detachment guard
                val prevEpoch = compiled.linearMemory.growthEpoch
                arena.grow(80_000)
                arena.writeF64(70_000, 12.5)
                val resGrown = saxpy.invokeArena(arena, iArg0 = 4, iArg1 = 0, fArg0 = 0.5)
                expect(resGrown).toBe(80_010)
                expect(compiled.linearMemory.growthEpoch > prevEpoch).toBe(true)
                expect(arena.readF64(70_000)).toBe(12.5)
            }

            val memOps = compiled.resolveNumericKernel("mem_ops_kernel")!!
            DynamoLinearArena(32).use { arena ->
                val res = memOps.invokeArena(arena, iArg0 = 7)
                expect(res).toBe(0x5A5A5A5A + 0x5A)
                expect(arena.readU8(8)).toBe(7)
            }

            val arr = doubleArrayOf(3.5, 4.5)
            expect(compiled.invokeFunction("raw_array_mem", arrayOf(arr, 1))).toBe(9.0)
            expect(arr[1]).toBe(9.0)

            expect(stats.wasmInvocations > 0L).toBe(true)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            compiled.close()
            engine.close()
        }
    }

    it("matchesDynamoInterpreterBitExactOnMathIntrinsicsErfFmaAndEdgeCases") {
        val mathFn = DynamoIrBuilder(
            id = "math_suite",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rT = allocReg(DynamoType.F64)
            val rAcc = allocReg(DynamoType.F64)

            loadParam(rX, 0)
            loadParam(rY, 1)
            sqrtF64(rAcc, rX)
            absF64(rT, rY)
            minF64(rAcc, rAcc, rT)
            maxF64(rAcc, rAcc, rX)
            floorF64(rT, rAcc)
            ceilF64(rAcc, rT)
            truncF64(rT, rAcc)
            copysignF64(rAcc, rT, rY)
            fmaF64(rT, rX, rY, rAcc)
            expF64(rAcc, rX)
            expm1F64(rT, rX)
            addF64(rAcc, rAcc, rT)
            logF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            log1pF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            powF64(rT, rX, rY)
            addF64(rAcc, rAcc, rT)
            sinF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            cosF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            tanhF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            sinhF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            coshF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            atan2F64(rT, rY, rX)
            addF64(rAcc, rAcc, rT)
            erfF64(rT, rX)
            addF64(rAcc, rAcc, rT)
            hypotF64(rT, rX, rY)
            addF64(rAcc, rAcc, rT)
            ret(rAcc)
        }.build()

        val erfOnlyFn = DynamoIrBuilder(
            id = "erf_only",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rRes = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            erfF64(rRes, rX)
            f64ToBitsI64(rBits, rRes)
            ret(rBits)
        }.build()

        val fmaOnlyFn = DynamoIrBuilder(
            id = "fma_only",
            params = listOf(
                DynamoParamDecl("a", DynamoType.F64),
                DynamoParamDecl("b", DynamoType.F64),
                DynamoParamDecl("c", DynamoType.F64)
            ),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.F64)
            val rC = allocReg(DynamoType.F64)
            val rRes = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rC, 2)
            fmaF64(rRes, rA, rB, rC)
            f64ToBitsI64(rBits, rRes)
            ret(rBits)
        }.build()

        val negZeroFn = DynamoIrBuilder(
            id = "neg_zero",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rZ = allocReg(DynamoType.F64)
            val rMul = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            constF64(rZ, 0.0)
            mulF64(rMul, rX, rZ)
            f64ToBitsI64(rBits, rMul)
            ret(rBits)
        }.build()

        val module = DynamoModule("math_parity", functions = listOf(mathFn, erfOnlyFn, fmaOnlyFn, negZeroFn))
        verifier.verifyModule(module)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O0)
        val stats = DynamoExecutionStats()
        val engine = WasmDynamoEngine(
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            stats = stats,
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val compiled = engine.compileModule(module, DynamoDefaultRuntimeHooks())
        try {
            val wasmMath = compiled.invokeFunction("math_suite", arrayOf(1.25, -0.5)) as Double
            val interpMath = interp.execute(mathFn, arrayOf(1.25, -0.5)) as Double
            expect(abs(wasmMath - interpMath) < 1e-14).toBe(true)

            for (x in doubleArrayOf(0.0, -0.0, 0.25, 0.84, 1.0, 2.5, 4.5, -3.2, 8.0, Double.POSITIVE_INFINITY)) {
                val wBits = compiled.invokeFunction("erf_only", arrayOf(x)) as Long
                val iBits = interp.execute(erfOnlyFn, arrayOf(x)) as Long
                expect(wBits).toBe(iBits)
            }

            val fmaCases = listOf(
                Triple(1e160, 1e160, -1e300),
                Triple(1.0 + 1e-15, 1.0 - 1e-15, -1.0),
                Triple(-0.0, 0.0, -0.0),
                Triple(1.25, -3.5, 0.125)
            )
            for ((a, b, c) in fmaCases) {
                val wBits = compiled.invokeFunction("fma_only", arrayOf(a, b, c)) as Long
                val iBits = interp.execute(fmaOnlyFn, arrayOf(a, b, c)) as Long
                expect(wBits).toBe(iBits)
            }

            expect(compiled.invokeFunction("neg_zero", arrayOf(-1.0))).toBe((-0.0).toRawBits())
            val nanBits = compiled.invokeFunction("neg_zero", arrayOf(Double.POSITIVE_INFINITY)) as Long
            expect(Double.fromBits(nanBits).isNaN()).toBe(true)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            compiled.close()
            engine.close()
        }
    }

    it("evictsModulesInvalidatesFilesAndCleansUpContextsDeterministically") {
        val fn = DynamoIrBuilder("ping", "ping", returnType = DynamoType.I32).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I32)
            constI32(r, 77)
            ret(r)
        }.build()
        val m1 = DynamoModule("m1", sourceFile = "src/a.ts", functions = listOf(fn))
        val m2 = DynamoModule("m2", sourceFile = "src/a.ts", functions = listOf(fn))

        val engine = WasmDynamoEngine()
        val c1 = engine.compileModule(m1, DynamoDefaultRuntimeHooks(), moduleKey = "k1")
        val c2 = engine.compileModule(m2, DynamoDefaultRuntimeHooks(), moduleKey = "k2")
        expect(engine.activeModuleCount).toBe(2)
        expect(c1.invokeFunction("ping")).toBe(77)

        expect(engine.evictModule("k1")).toBe(true)
        expect(c1.isClosed).toBe(true)
        expect(engine.activeModuleCount).toBe(1)
        expect { c1.invokeFunction("ping") }.toThrow(DynamoException::class)

        expect(engine.invalidateFile("src/a.ts")).toBe(1)
        expect(c2.isClosed).toBe(true)
        expect(engine.activeModuleCount).toBe(0)

        engine.close()
        expect(engine.isClosed).toBe(true)
        expect(WasmContextRegistry.activeCount).toBe(0)
    }

    it("syncsLinearArenaCoherentlyAroundExternalCallDirectHostCalls") {
        val arenaHostFn = DynamoIrBuilder(
            id = "arena_host_roundtrip",
            params = listOf(DynamoParamDecl("tag", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rTag = allocReg(DynamoType.I32)
            val rOff0 = allocReg(DynamoType.I32)
            val rOff1 = allocReg(DynamoType.I32)
            val rHookRes = allocReg(DynamoType.I32)
            val rUpdated = allocReg(DynamoType.I32)
            val rSum = allocReg(DynamoType.I32)
            loadParam(rTag, 0)
            constI32(rOff0, 0)
            constI32(rOff1, 4)
            memStoreI32(rOff0, rTag)
            callDirect(rHookRes, "host_mutate_arena", intArrayOf(rOff0))
            memLoadI32(rUpdated, rOff1)
            addI32(rSum, rHookRes, rUpdated)
            ret(rSum)
        }.build()
        val mod = DynamoModule("arena_host_mod", functions = listOf(arenaHostFn))
        verifier.verifyModule(mod)

        val arena = DynamoLinearArena(64)
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun callDirect(functionName: String, args: Array<Any?>): Any? {
                if (functionName == "host_mutate_arena") {
                    val off = (args[0] as Number).toInt()
                    val observed = arena.readI32(off)
                    arena.writeI32(off + 4, observed * 3)
                    return observed + 10
                }
                return super.callDirect(functionName, args)
            }
        }
        val stats = DynamoExecutionStats()
        val engine = WasmDynamoEngine(
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            stats = stats,
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val compiled = engine.compileModule(mod, hooks)
        try {
            val kernel = compiled.resolveNumericKernel("arena_host_roundtrip")
                ?: throw IllegalStateException("Missing numeric kernel")
            val result = kernel.invokeArena(arena, iArg0 = 7)
            expect(result).toBe((7 + 10) + (7 * 3))
            expect(arena.readI32(0)).toBe(7)
            expect(arena.readI32(4)).toBe(21)
            expect(stats.wasmInvocations > 0L).toBe(true)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            arena.close()
            compiled.close()
            engine.close()
        }
    }
}
