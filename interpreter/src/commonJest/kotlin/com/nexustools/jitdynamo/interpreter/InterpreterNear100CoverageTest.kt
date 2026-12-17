package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoSourceSpan
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class Near100InterpHooks : DynamoDefaultRuntimeHooks() {
    var backEdgeCallbacks = 0
    var capturedFormattedTrace: List<String> = emptyList()
    var capturedLinesCount = 0
    var interpreterRef: DynamoInterpreter? = null

    override fun onLoopBackEdge() {
        backEdgeCallbacks++
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        if (functionName == "captureTrace") {
            capturedFormattedTrace = interpreterRef?.currentStackTrace().orEmpty()
            capturedLinesCount = interpreterRef?.captureStackTrace()?.size ?: 0
            return capturedLinesCount
        }
        if (functionName == "throwHost") {
            throw IllegalStateException("host_boom")
        }
        return "$functionName:${args.size}"
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        if (receiver is DynamoGenerator && methodName == "step") {
            return receiver.step(args.firstOrNull())
        }
        if (methodName == "m") {
            return "method_m:${args.size}"
        }
        return super.callMethod(receiver, methodName, args)
    }

    override fun getProperty(target: Any?, name: String): Any? {
        if (target is DynamoGeneratorStep && name == "value") {
            return target.value
        }
        return super.getProperty(target, name)
    }

    override fun construct(callee: Any?, args: Array<Any?>): Any? =
        if (callee == "ctor") "constructed:${args.size}" else super.construct(callee, args)
}

@JestSuite
val interpreterNear100CoverageTestSuite = jestSuite("InterpreterNear100CoverageTest") {
    val verifier = DynamoIrVerifier()

    it("exercisesGeneratorSendThrowCatchNestedYieldsAndDoneThrow") {
        val hooks = Near100InterpHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        // 1. Generator with try/catch that catches throwException, yields recovery value, then returns sent value
        val tryGenFn = DynamoIrBuilder(
            id = "try_gen",
            returnType = DynamoType.Dynamic,
            isGenerator = true,
            sourceSpan = DynamoSourceSpan("gen.js", 10, 0, 20, 0)
        ).apply {
            val rOne = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rSent = allocReg(DynamoType.Dynamic)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rPrefix = allocReg(DynamoType.Str)
            val rMsg = allocReg(DynamoType.Dynamic)
            val rUnused = allocReg(DynamoType.Dynamic)

            val bTry = createBlock("try_blk")
            val bCatch = createBlock("catch_blk")

            switchToBlock(bTry)
            constI64(rOne, 1L)
            yieldValue(rSent, rOne)
            constI64(rTwo, 2L)
            yieldValue(rUnused, rTwo)
            ret(rSent)

            switchToBlock(bCatch)
            catchException(rCaught)
            constStr(rPrefix, "caught:")
            dynBinary(DynamoOpcode.DYN_CONCAT, rMsg, rPrefix, rCaught)
            yieldValue(rSent, rMsg)
            ret(rSent)

            addTryRegion(bTry, bTry, catchBlock = bCatch, catchReg = rCaught)
        }.build()
        verifier.verify(tryGenFn)

        val gen1 = interpreter.execute(tryGenFn) as DynamoGenerator
        expect(gen1.step()).toEqual(DynamoGeneratorStep(1L, done = false))
        val recoveredStep = gen1.throwException("boom_payload", DynamoException("boom_payload"))
        expect(recoveredStep).toEqual(DynamoGeneratorStep("caught:boom_payload", done = false))
        val doneStep = gen1.step("final_input")
        expect(doneStep).toEqual(DynamoGeneratorStep("final_input", done = true))
        expect(gen1.isDone).toBe(true)
        // Calling throwException on completed generator rethrows immediately
        expect {
            gen1.throwException("after_done", IllegalStateException("after_done"))
        }.toThrow(IllegalStateException::class)

        // 2. Generator with no catch block: throwException propagates and marks generator done
        val unguardedGen = DynamoIrBuilder("unguarded_gen", returnType = DynamoType.I64, isGenerator = true).apply {
            val rOne = allocReg(DynamoType.I64)
            val rSent = allocReg(DynamoType.I64)
            constI64(rOne, 5L)
            yieldValue(rSent, rOne)
            ret(rSent)
        }.build()
        val gen2 = interpreter.execute(unguardedGen) as DynamoGenerator
        expect(gen2.step()).toEqual(DynamoGeneratorStep(5L, done = false))
        expect {
            gen2.throwException("uncaught", IllegalArgumentException("uncaught"))
        }.toThrow(IllegalArgumentException::class)
        expect(gen2.isDone).toBe(true)

        // 3. Nested generators: outer forwards inner yields and receives step(sentValue)
        val innerGen = DynamoIrBuilder("inner_gen", returnType = DynamoType.I64, isGenerator = true).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rSent = allocReg(DynamoType.I64)
            constI64(rA, 100L)
            constI64(rB, 200L)
            yieldValue(rSent, rA)
            addI64(rB, rB, rSent)
            yieldValue(rSent, rB)
            ret(rB)
        }.build()
        val outerGen = DynamoIrBuilder("outer_gen", returnType = DynamoType.I64, isGenerator = true).apply {
            val rSub = allocReg(DynamoType.Dynamic)
            val rStep1 = allocReg(DynamoType.Dynamic)
            val rStep2 = allocReg(DynamoType.Dynamic)
            val rVal1 = allocReg(DynamoType.Dynamic)
            val rVal2 = allocReg(DynamoType.Dynamic)
            val rTen = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val rUnused = allocReg(DynamoType.Dynamic)

            callDirect(rSub, "inner_gen")
            callVirtual(rStep1, rSub, "step")
            getField(rVal1, rStep1, "value")
            yieldValue(rUnused, rVal1)
            constI64(rTen, 10L)
            callVirtual(rStep2, rSub, "step", intArrayOf(rTen))
            getField(rVal2, rStep2, "value")
            yieldValue(rUnused, rVal2)
            unbox(rOut, rVal2, DynamoType.I64)
            ret(rOut)
        }.build()
        val mod = interpreter.compileModule(DynamoModule("nested_gen_mod", functions = listOf(innerGen, outerGen)))
        val gOuter = mod.invokeFunction("outer_gen") as DynamoGenerator
        expect(gOuter.step()).toEqual(DynamoGeneratorStep(100L, done = false))
        expect(gOuter.step()).toEqual(DynamoGeneratorStep(210L, done = false))
        expect(gOuter.step()).toEqual(DynamoGeneratorStep(210L, done = true))
        val gInner = mod.invokeFunction("inner_gen") as DynamoGenerator
        expect(gInner.step().value).toBe(100L)
        expect(gInner.step(25L)).toEqual(DynamoGeneratorStep(225L, done = false))
        expect(gInner.step()).toEqual(DynamoGeneratorStep(225L, done = true))
    }

    it("exercisesEmptyFunctionNestedTryFinallyThrowInCatchAndFinallyAndDiscardRegs") {
        val hooks = Near100InterpHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)
        hooks.interpreterRef = interpreter

        // 1. Empty function (flatInstructions.isEmpty())
        val emptyFn = DynamoFunctionDecl("empty_fn", "empty_fn", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        expect(interpreter.execute(emptyFn)).toBe(Unit)

        // 2. Nested try-finally with RETURN inside inner try (chains inner -> outer finally) & RETURN_VOID inside finally
        val nestedReturnFinally = DynamoIrBuilder("nested_ret_fin", returnType = DynamoType.I64).apply {
            val rRes = allocReg(DynamoType.I64)
            val rFlag = allocReg(DynamoType.I64)
            val bOuterTry = createBlock("outer_try")
            val bInnerTry = createBlock("inner_try")
            val bInnerFin = createBlock("inner_fin")
            val bOuterFin = createBlock("outer_fin")
            val bAfter = createBlock("after")

            switchToBlock(bOuterTry)
            jump(bInnerTry)

            switchToBlock(bInnerTry)
            constI64(rRes, 77L)
            ret(rRes)

            switchToBlock(bInnerFin)
            constI64(rFlag, 1L)
            defineEnv("inner_fin_ran", rFlag)
            jump(bOuterFin)

            switchToBlock(bOuterFin)
            constI64(rFlag, 2L)
            defineEnv("outer_fin_ran", rFlag)
            retVoid()

            switchToBlock(bAfter)
            ret(rRes)

            addTryRegion(bOuterTry, bInnerFin, catchBlock = bOuterFin, finallyBlock = bOuterFin)
            addTryRegion(bInnerTry, bInnerTry, catchBlock = bInnerFin, finallyBlock = bInnerFin)
        }.build()
        verifier.verify(nestedReturnFinally)
        expect(interpreter.execute(nestedReturnFinally)).toBe(77L)
        expect(hooks.loadEnv("inner_fin_ran")).toBe(1L)
        expect(hooks.loadEnv("outer_fin_ran")).toBe(2L)

        // 3. Nested try-finally with JUMP out of inner try across both finally blocks
        val nestedJumpFinally = DynamoIrBuilder("nested_jump_fin", returnType = DynamoType.I64).apply {
            val rOut = allocReg(DynamoType.I64)
            val rFlag = allocReg(DynamoType.I64)
            val bOuterTry = createBlock("outer_try")
            val bInnerTry = createBlock("inner_try")
            val bInnerFin = createBlock("inner_fin")
            val bOuterFin = createBlock("outer_fin")
            val bExit = createBlock("exit")

            switchToBlock(bOuterTry)
            jump(bInnerTry)

            switchToBlock(bInnerTry)
            constI64(rOut, 99L)
            jump(bExit)

            switchToBlock(bInnerFin)
            constI64(rFlag, 10L)
            defineEnv("j_inner", rFlag)
            jump(bExit)

            switchToBlock(bOuterFin)
            constI64(rFlag, 20L)
            defineEnv("j_outer", rFlag)
            jump(bExit)

            switchToBlock(bExit)
            ret(rOut)

            addTryRegion(bOuterTry, bInnerFin, catchBlock = bOuterFin, finallyBlock = bOuterFin)
            addTryRegion(bInnerTry, bInnerTry, catchBlock = bInnerFin, finallyBlock = bInnerFin)
        }.build()
        verifier.verify(nestedJumpFinally)
        expect(interpreter.execute(nestedJumpFinally)).toBe(99L)
        expect(hooks.loadEnv("j_inner")).toBe(10L)
        expect(hooks.loadEnv("j_outer")).toBe(20L)

        // 4. Throw inside catch block that has a finally block -> PendingFinally(RETHROW_EXCEPTION) runs finally then rethrows
        val throwInCatchWithFin = DynamoIrBuilder("throw_in_catch_fin", returnType = DynamoType.Void).apply {
            val rErr = allocReg(DynamoType.Str)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rDone = allocReg(DynamoType.Bool)
            val bTry = createBlock("try_blk")
            val bCatch = createBlock("catch_blk")
            val bFin = createBlock("fin_blk")
            val bAfter = createBlock("after")

            switchToBlock(bTry)
            constStr(rErr, "err1")
            throwEx(rErr)

            switchToBlock(bCatch)
            catchException(rCaught)
            constStr(rErr, "err_from_catch")
            throwEx(rErr)

            switchToBlock(bFin)
            constBool(rDone, true)
            defineEnv("catch_rethrow_fin_ran", rDone)
            jump(bAfter)

            switchToBlock(bAfter)
            retVoid()

            addTryRegion(bTry, bTry, catchBlock = bCatch, finallyBlock = bFin, catchReg = rCaught)
        }.build()
        verifier.verify(throwInCatchWithFin)
        var rethrown: DynamoException? = null
        try {
            interpreter.execute(throwInCatchWithFin)
        } catch (e: DynamoException) {
            rethrown = e
        }
        expect(rethrown).toBeNotNull()
        expect(rethrown!!.payload).toBe("err_from_catch")
        expect(hooks.loadEnv("catch_rethrow_fin_ran")).toBe(true)

        // 5. Throw inside finally block itself -> consumePendingFinallyOnThrow unwinds to outer catch
        val throwInFinally = DynamoIrBuilder("throw_in_fin", returnType = DynamoType.Dynamic).apply {
            val rVal = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Str)
            val rCaught = allocReg(DynamoType.Dynamic)
            val bOuterTry = createBlock("outer_try")
            val bInnerTry = createBlock("inner_try")
            val bInnerFin = createBlock("inner_fin")
            val bOuterCatch = createBlock("outer_catch")

            switchToBlock(bOuterTry)
            jump(bInnerTry)

            switchToBlock(bInnerTry)
            constI64(rVal, 1L)
            ret(rVal)

            switchToBlock(bInnerFin)
            constStr(rErr, "fin_boom")
            throwEx(rErr)

            switchToBlock(bOuterCatch)
            catchException(rCaught)
            ret(rCaught)

            addTryRegion(bOuterTry, bInnerFin, catchBlock = bOuterCatch, catchReg = rCaught)
            addTryRegion(bInnerTry, bInnerTry, catchBlock = bInnerFin, finallyBlock = bInnerFin)
        }.build()
        verifier.verify(throwInFinally)
        expect(interpreter.execute(throwInFinally)).toBe("fin_boom")
    }

    it("exercisesDiscardedDstLinesEmptySwitchByRefFalseLoopBudgetAndHostThrow") {
        val hooks = Near100InterpHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)
        hooks.interpreterRef = interpreter

        // 1. Discarded dst (-1), line >= 0, pool constants, MOVE F32->F64, UNBOX/DYN_CAST null typeArg, NEW_OBJECT null sym, ALLOC_CELL srcA=-1
        val miscFn = DynamoIrBuilder(
            id = "misc_lines_fn",
            params = listOf(DynamoParamDecl("p0", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic,
            sourceSpan = DynamoSourceSpan("misc.kt", 1, 0, 50, 0),
            frameDescriptor = com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor(
                canonicalId = "misc_lines_fn",
                originalFunctionName = "misc_lines_fn",
                sourceFile = "misc.kt"
            )
        ).apply {
            val rP = allocReg(DynamoType.Dynamic)
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rF32 = allocReg(DynamoType.F32)
            val rF64 = allocReg(DynamoType.F64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rKey = allocReg(DynamoType.Str)
            val rVal = allocReg(DynamoType.I64)
            val rCtor = allocReg(DynamoType.Str)
            val rCell = allocReg(DynamoType.Dynamic)
            val rUnbox = allocReg(DynamoType.I64)
            val rCast = allocReg(DynamoType.Str)

            loadParam(rP, 0)
            constI32(rI32, 42)
            constI64(rI64, 100L)
            constF64(rF64, 3.25)
            move(rF32, rF64)
            move(rF64, rF32) // F32 -> F64 in MOVE
            move(rObj, rI64) // I64 -> Dynamic in MOVE

            // Empty switch table (default fallback)
            val bSw = createBlock("after_sw")
            emit(DynamoInstruction(DynamoOpcode.SWITCH_TABLE, srcA = rI64, targetBlock = bSw, switchKeys = longArrayOf(), switchTargets = intArrayOf()))
            switchToBlock(bSw)

            emit(DynamoInstruction(DynamoOpcode.NEW_OBJECT, dst = rObj, symbolIndex = -1, line = 10))
            constStr(rKey, "k")
            constI64(rVal, 5L)
            emit(DynamoInstruction(DynamoOpcode.SET_FIELD, srcA = rObj, srcB = rVal, symbolIndex = addSymbol("f"), line = 11))
            emit(DynamoInstruction(DynamoOpcode.GET_FIELD, dst = -1, srcA = rObj, symbolIndex = addSymbol("f"), line = 12))
            emit(DynamoInstruction(DynamoOpcode.SET_INDEX, srcA = rObj, srcB = rKey, srcC = rVal, line = 13))
            emit(DynamoInstruction(DynamoOpcode.GET_INDEX, dst = -1, srcA = rObj, srcB = rKey, line = 14))
            emit(DynamoInstruction(DynamoOpcode.DELETE_PROP, dst = -1, srcA = rObj, symbolIndex = addSymbol("f")))
            emit(DynamoInstruction(DynamoOpcode.DELETE_INDEX, dst = -1, srcA = rObj, srcB = rKey))
            emit(DynamoInstruction(DynamoOpcode.SET_STATIC, srcA = rVal, symbolIndex = addSymbol("S.x")))
            emit(DynamoInstruction(DynamoOpcode.GET_STATIC, dst = -1, symbolIndex = addSymbol("S.x")))
            constStr(rCtor, "ctor")
            emit(DynamoInstruction(DynamoOpcode.CONSTRUCT, dst = -1, srcA = rCtor, line = 15))
            emit(DynamoInstruction(DynamoOpcode.CALL_DIRECT, dst = -1, symbolIndex = addSymbol("captureTrace"), line = 16))
            emit(DynamoInstruction(DynamoOpcode.CALL_VIRTUAL, dst = -1, srcA = rObj, symbolIndex = addSymbol("m"), line = 17))
            emit(DynamoInstruction(DynamoOpcode.CALL_DYNAMIC, dst = -1, srcA = rP, srcB = rObj, line = 18))
            emit(DynamoInstruction(DynamoOpcode.AWAIT, dst = -1, srcA = rVal))
            emit(DynamoInstruction(DynamoOpcode.ALLOC_CELL, dst = rCell, srcA = -1))
            val rBoxedNum = allocReg(DynamoType.Dynamic)
            move(rBoxedNum, rI64)
            emit(DynamoInstruction(DynamoOpcode.UNBOX, dst = rUnbox, srcA = rBoxedNum, typeArg = null))
            emit(DynamoInstruction(DynamoOpcode.DYN_CAST, dst = rCast, srcA = rUnbox, typeArg = null))
            ret(rCast)
        }.build()
        val callable = { "called" }
        expect(interpreter.execute(miscFn, arrayOf(callable))).toBe("100")
        expect(hooks.capturedLinesCount).toBe(1)
        expect(hooks.capturedFormattedTrace.first().contains("misc.kt:16")).toBe(true)

        // 2. Capture with captureIsByRef = false (LOAD_ENV / STORE_ENV direct captures array mutation)
        val nonRefCapture = DynamoIrBuilder(
            "non_ref_cap",
            returnType = DynamoType.I64,
            captureNames = listOf("capA"),
            captureIsByRef = booleanArrayOf(false)
        ).apply {
            val rV = allocReg(DynamoType.I64)
            constI64(rV, 55L)
            storeEnv("capA", rV)
            loadEnv(rV, "capA")
            ret(rV)
        }.build()
        expect(interpreter.execute(nonRefCapture, captures = arrayOf(0L))).toBe(55L)

        // 3. Loop >= 260 iterations triggering hooks.onLoopBackEdge()
        val loopFn = DynamoIrBuilder("loop_budget", returnType = DynamoType.I64).apply {
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rLim = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            constI64(rLim, 260L)
            jump(bLoop)

            switchToBlock(bLoop)
            addI64(rI, rI, rOne)
            cmpI64(rCond, rI, rLim, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bLoop, bExit)

            switchToBlock(bExit)
            ret(rI)
        }.build()
        expect(interpreter.execute(loopFn)).toBe(260L)
        expect(hooks.backEdgeCallbacks).toBe(1)

        // 4. Uncaught host exception thrown from hook attaches stackTraceLines
        val hostThrowFn = DynamoIrBuilder("host_throw_fn", returnType = DynamoType.Void, sourceSpan = DynamoSourceSpan("host.kt", 42, 0, 42, 0)).apply {
            val rOut = allocReg(DynamoType.Dynamic)
            emit(DynamoInstruction(DynamoOpcode.CALL_DIRECT, dst = rOut, symbolIndex = addSymbol("throwHost"), line = 42))
            retVoid()
        }.build()
        expect {
            interpreter.execute(hostThrowFn)
        }.toThrow(IllegalStateException::class)
    }

    it("exercisesInterpreterEvictionPoolingPromotionFailuresAndCustomO0Pass") {
        val hooks = Near100InterpHooks()
        var promotionCalls = 0
        var promotionFailures = 0
        val policy = DynamoTieringPolicy(
            invocationThreshold = 2,
            loopBackEdgeThreshold = 5,
            onPromotionFailure = { _, _ -> promotionFailures++ }
        )
        var customPassRan = false
        val customPass = object : com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass {
            override val id = "o0_custom"
            override val phase = com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase.PRE_SIMPLIFY
            override fun optimize(
                module: com.nexustools.jitdynamo.ir.DynamoModule,
                context: com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
            ): com.nexustools.jitdynamo.ir.DynamoModule {
                customPassRan = true
                return module
            }
        }
        val interpreter = DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            onTierPromotionRequested = {
                promotionCalls++
                if (promotionCalls == 1) {
                    throw IllegalStateException("promo_fail")
                }
            },
            optimizationLevel = DynamoOptimizationLevel.O0,
            customPasses = listOf(customPass)
        )

        // Recursive function exceeding MAX_POOLED_FRAMES (8) exercises frame pool overflow + promotion failure + success
        val recFn = DynamoIrBuilder("rec_pool", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rNext = allocReg(DynamoType.I64)
            val rSub = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bBase = createBlock("base")
            val bRec = createBlock("rec")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.LE)
            branchIfTrue(rCond, bBase, bRec)

            switchToBlock(bBase)
            ret(rZero)

            switchToBlock(bRec)
            constI64(rOne, 1L)
            subI64(rNext, rN, rOne)
            callDirect(rSub, "rec_pool", intArrayOf(rNext))
            addI64(rSub, rSub, rOne)
            ret(rSub)
        }.build()

        val mod = interpreter.compileModule(DynamoModule("pool_mod", functions = listOf(recFn)))
        expect(customPassRan).toBe(true)
        expect(mod.invokeFunction("rec_pool", arrayOf(10L))).toBe(10L)
        expect(promotionFailures).toBe(1)
        expect(interpreter.stats.promotionFailures).toBe(1L)

        // Second function succeeding promotion
        val promoOkFn = DynamoIrBuilder("promo_ok", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        interpreter.execute(promoOkFn)
        interpreter.execute(promoOkFn) // hits invocationThreshold=2
        expect(interpreter.stats.tierPromotions).toBe(1L)

        // Double close on DynamoInterpretedModule + evictModule paths + close()
        mod.close()
        mod.close() // idempotent second close
        expect(interpreter.evictModule("promo_ok")).toBe(true)
        expect(interpreter.evictModule("nonexistent")).toBe(false)

        val mod2 = interpreter.compileModule(DynamoModule("evict_mod", functions = listOf(promoOkFn)))
        expect(interpreter.findCompiledFunction("promo_ok")).toBeNotNull()
        expect(interpreter.evictModule("evict_mod")).toBe(true)
        expect(interpreter.findCompiledFunction("promo_ok")).toBeNull()
        mod2.close()
        interpreter.close()
    }
}
