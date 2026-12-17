package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class CovShape(
    override val dynamoShapeId: Int,
    private val map: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = slots[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        slots[slot] = value
    }
    override fun resolveDynamoSlot(name: String): Int = map[name] ?: -1
}

private class CovInterpreterHooks : DynamoDefaultRuntimeHooks() {
    var lastDirectFn: String? = null
    var lastMethodCall: String? = null

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        lastDirectFn = functionName
        return "$functionName:${args.size}"
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        lastMethodCall = methodName
        return "fallback:$methodName:${args.size}"
    }
}

@JestSuite
val dynamoInterpreterCoverageTestSuite = jestSuite("DynamoInterpreterCoverageTest") {
    val verifier = DynamoIrVerifier()
    fun emptyIntArray(): IntArray = IntArray(0)

    it("exercisesUnoptimizedOpcodesConversionsNarrowTypesAndConditions") {
        val hooks = CovInterpreterHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        // All I64, F64, bitwise, compare, conv, move, switch, and cross-type register reads/writes at O0
        val opsFn = DynamoIrBuilder(
            id = "o0_ops",
            params = listOf(
                DynamoParamDecl("x", DynamoType.I64),
                DynamoParamDecl("y", DynamoType.I64),
                DynamoParamDecl("fx", DynamoType.F64),
                DynamoParamDecl("fy", DynamoType.F64),
                DynamoParamDecl("dyn", DynamoType.Dynamic)
            ),
            returnType = DynamoType.Dynamic
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rY = allocReg(DynamoType.I64)
            val rFx = allocReg(DynamoType.F64)
            val rFy = allocReg(DynamoType.F64)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rI32 = allocReg(DynamoType.I32)
            val rF32 = allocReg(DynamoType.F32)
            val rF64Copy = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rMissingParam = allocReg(DynamoType.Dynamic)
            val rTmp = allocReg(DynamoType.I64)
            val rFTmp = allocReg(DynamoType.F64)
            val rSwitchOut = allocReg(DynamoType.I64)

            // Registers covering every non-primitive DynamoType in writeI64/readBoxed/writeBoxed
            val rRef = allocReg(DynamoType.Ref("Box"))
            val rGen = allocReg(DynamoType.GenericRef("List", listOf(DynamoType.I64)))
            val rUnion = allocReg(DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str)))
            val rArrT = allocReg(DynamoType.ArrayOf(DynamoType.I64))
            val rMapT = allocReg(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
            val rTupT = allocReg(DynamoType.Tuple(listOf(DynamoType.I64)))
            val rNullT = allocReg(DynamoType.Nullable(DynamoType.I64))
            val rByRef = allocReg(DynamoType.ByRef(DynamoType.I64))
            val rTV = allocReg(DynamoType.TypeVar("T"))
            val rFnT = allocReg(DynamoType.FunctionType(emptyList(), DynamoType.Void))

            val bEntry = createBlock("entry")
            val bF64Cond = createBlock("f64_cond")
            val bSw1 = createBlock("sw1")
            val bSwDef = createBlock("sw_def")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rX, 0)
            loadParam(rY, 1)
            loadParam(rFx, 2)
            loadParam(rFy, 3)
            loadParam(rDyn, 4)
            loadParam(rMissingParam, 99) // out of bounds -> null
            constI32(rDyn, 7) // CONST_I32 into Dynamic
            constBytes(rDyn, byteArrayOf(1, 2)) // CONST_BYTES at O0

            // Integer arithmetic & bitwise
            addI64(rTmp, rX, rY)
            subI64(rTmp, rTmp, rY)
            mulI64(rTmp, rTmp, rY)
            divI64(rTmp, rTmp, rY)
            remI64(rTmp, rTmp, rY)
            negI64(rTmp, rTmp)
            andI64(rTmp, rX, rY)
            orI64(rTmp, rX, rY)
            xorI64(rTmp, rX, rY)
            shlI64(rTmp, rX, rY)
            shrI64(rTmp, rX, rY)
            ushrI64(rTmp, rX, rY)
            for (p in DynamoCmpPredicate.entries) {
                cmpI64(rBool, rX, rY, p)
            }

            // Floating arithmetic & comparisons & MOVE
            addF64(rFTmp, rFx, rFy)
            subF64(rFTmp, rFTmp, rFy)
            mulF64(rFTmp, rFTmp, rFy)
            divF64(rFTmp, rFTmp, rFy)
            remF64(rFTmp, rFTmp, rFy)
            negF64(rFTmp, rFTmp)
            move(rF64Copy, rFTmp)
            for (p in DynamoCmpPredicate.entries) {
                cmpF64(rBool, rFx, rFy, p)
            }
            convI64ToF64(rFTmp, rX)
            convF64ToI64(rTmp, rFx)
            convI64ToI32(rI32, rX)
            convI32ToI64(rTmp, rI32)

            // Cross-type writes/reads across I8/U8/I16/F32/F64/Dynamic/non-primitives
            addI64(rI8, rX, rY)
            addI64(rU8, rX, rY)
            addI64(rI16, rX, rY)
            addI64(rF32, rX, rY)
            addI64(rF64Copy, rX, rY)
            addI64(rRef, rX, rY)
            addI64(rGen, rX, rY)
            addI64(rUnion, rX, rY)
            addI64(rArrT, rX, rY)
            addI64(rMapT, rX, rY)
            addI64(rTupT, rX, rY)
            addI64(rNullT, rX, rY)
            addI64(rByRef, rX, rY)
            addI64(rTV, rX, rY)
            addI64(rFnT, rX, rY)

            // Cross-type F64 and Bool writes/reads
            addF64(rTmp, rFx, rFy) // F64 -> I64
            addF64(rDyn, rX, rFx) // I64 + F64 -> Dynamic
            addI64(rTmp, rFx, rDyn) // readI64(F64), readI64(Dynamic)
            cmpI64(rF64Copy, rX, rY, DynamoCmpPredicate.NE) // writeBool(F64)
            cmpI64(rDyn, rX, rY, DynamoCmpPredicate.LT) // writeBool(Dynamic)

            // Write/read boxed on all narrow/generic/typevar registers
            constI64(rTmp, 5L)
            box(rI8, rTmp, DynamoType.I8)
            box(rU8, rTmp, DynamoType.U8)
            box(rI16, rTmp, DynamoType.I16)
            box(rF32, rFTmp, DynamoType.F32)
            box(rTV, rTmp, DynamoType.TypeVar("T"))
            strConcatN(rDyn, intArrayOf(rX, rY))

            // Branch on F64 condition
            branchIfTrue(rFx, bF64Cond, bSwDef)

            switchToBlock(bF64Cond)
            switchTable(rX, longArrayOf(10L), intArrayOf(bSw1), bSwDef)

            switchToBlock(bSw1)
            constI64(rSwitchOut, 100L)
            jump(bExit)

            switchToBlock(bSwDef)
            constI64(rSwitchOut, 200L)
            jump(bExit)

            switchToBlock(bExit)
            newArray(rDyn, intArrayOf(rSwitchOut, rI8, rU8, rI16, rF32, rTV, rMissingParam))
            ret(rDyn)
        }.build()
        verifier.verify(opsFn)

        @Suppress("UNCHECKED_CAST")
        val res1 = interpreter.execute(opsFn, arrayOf(10L, 3L, 4.5, 1.5, 2L)) as List<Any?>
        expect(res1[0]).toBe(100L)
        expect(res1[1]).toBe(5.toByte())
        expect(res1[2]).toBe(5)
        expect(res1[3]).toBe(5.toShort())
        expect(res1[4]).toBe(10.0f)
        expect(res1[5]).toBe(5L)
        expect(res1[6]).toBeNull()

        // NaN / 0.0 F64 condition takes false branch -> default switch target
        @Suppress("UNCHECKED_CAST")
        val res2 = interpreter.execute(opsFn, arrayOf(99L, 3L, Double.NaN, 1.5, 2L)) as List<Any?>
        expect(res2[0]).toBe(200L)
    }

    it("exercisesCallMethodIcSlotsDuplicateNamesAndUnregisteredClosureFallbacks") {
        val hooks = CovInterpreterHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        // 1. CALL_METHOD_IC hitting cached callable slot (2nd call), null slot (fallback to callMethod), and megamorphic
        val icFn = DynamoIrBuilder(
            "call_ic_cov",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rObj = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.Dynamic)
            val slot = allocIcSlot("m")
            loadParam(rObj, 0)
            callMethodIc(rRes, rObj, "m", emptyIntArray(), slot)
            ret(rRes)
        }.build()
        verifier.verify(icFn)
        val compiledIc = interpreter.compileFunction(icFn)

        val fnSlot: (Array<Any?>) -> Any? = { "slot_ok" }
        val shapeHit = CovShape(1, mapOf("m" to 0), arrayOf(fnSlot))
        expect(compiledIc.invoke(arrayOf(shapeHit))).toBe("slot_ok") // miss -> resolve -> record
        expect(compiledIc.invoke(arrayOf(shapeHit))).toBe("slot_ok") // cached hit with non-null member
        expect(interpreter.stats.icHits).toBe(1L)

        val nullMemberShape = CovShape(2, mapOf("m" to 0), arrayOf(null))
        expect(compiledIc.invoke(arrayOf(nullMemberShape))).toBe("fallback:m:0") // miss -> null member
        expect(compiledIc.invoke(arrayOf(nullMemberShape))).toBe("fallback:m:0") // hit -> null member -> hooks.callMethod

        // Push IC to MEGAMORPHIC
        for (sid in 3..6) {
            compiledIc.invoke(arrayOf(CovShape(sid, mapOf("m" to 0), arrayOf(fnSlot))))
        }
        expect(compiledIc.icSlots[0].state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(compiledIc.invoke(arrayOf(shapeHit))).toBe("fallback:m:0") // megamorphic -> hooks.callMethod

        // 2. Duplicate function names in compileModule, compileFunction, and nestedFunctions
        val dupA = DynamoIrBuilder("dup_a", name = "shared_name", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        val dupB = DynamoIrBuilder("dup_b", name = "shared_name", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 2L)
            ret(r)
        }.build()
        val mod = interpreter.compileModule(DynamoModule("dup_mod", functions = listOf(dupA, dupB)))
        expect(mod.invokeFunction("shared_name")).toBe(2L)
        expect(mod.invokeFunction("dup_b")).toBe(2L)

        val nested1 = DynamoIrBuilder("n1", name = "dup_nested", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 10L)
            ret(r)
        }.build()
        val nested2 = DynamoIrBuilder("n2", name = "dup_nested", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 20L)
            ret(r)
        }.build()
        val parentWithDupNested = DynamoIrBuilder("parent_dup", name = "shared_name", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 30L)
            ret(r)
            addNestedFunction(nested1)
            addNestedFunction(nested2)
        }.build()
        expect(interpreter.execute(parentWithDupNested)).toBe(30L)

        // 3. executeFunction fallback (interpretedFunction == null) with local regex/template/artifact caches + generator closure
        val rxDesc = DynamoRegexDescriptor("z+", "i", DynamoRegexDialect.ECMASCRIPT)
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.DATE, "Y-m-d")
        val artDesc = DynamoPrecompiledArtifactDescriptor("tag", "k", payload = mapOf("v" to 9))

        val sharedIdClosure1 = DynamoFunctionDecl(
            id = "colliding_closure",
            name = "colliding_closure",
            returnType = DynamoType.Dynamic,
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    label = "entry",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = 1, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = 2, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.NEW_ARRAY, dst = 3, argRegs = intArrayOf(0, 1, 2)),
                        DynamoInstruction(DynamoOpcode.RETURN, srcA = 3)
                    )
                )
            ),
            registerCount = 4,
            registerTypes = listOf(DynamoType.Dynamic, DynamoType.Dynamic, DynamoType.Dynamic, DynamoType.Dynamic),
            constantPool = DynamoConstantPool(
                regexDescriptors = arrayOf(rxDesc),
                formatTemplates = arrayOf(fmtDesc),
                precompiledArtifacts = arrayOf(artDesc)
            )
        )
        val sharedIdGenClosure = DynamoIrBuilder(
            id = "colliding_gen_closure",
            returnType = DynamoType.Dynamic,
            isGenerator = true
        ).apply {
            val r1 = allocReg(DynamoType.I64)
            val rUnused = allocReg(DynamoType.Dynamic)
            constI64(r1, 55L)
            yieldValue(rUnused, r1)
            ret(r1)
        }.build()

        val outerFirst = DynamoIrBuilder("outer_first", returnType = DynamoType.Dynamic).apply {
            val rC = allocReg(DynamoType.Dynamic)
            val rG = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            makeClosure(rC, "colliding_closure")
            makeClosure(rG, "colliding_gen_closure")
            newArray(rOut, intArrayOf(rC, rG))
            ret(rOut)
            addNestedFunction(sharedIdClosure1)
            addNestedFunction(sharedIdGenClosure)
        }.build()

        // Overwrite globalFunctionRegistry["colliding_closure"] and ["colliding_gen_closure"] with distinct declarations
        val collidingReplacement = DynamoIrBuilder("colliding_closure", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 0L)
            ret(r)
        }.build()
        val collidingGenReplacement = DynamoIrBuilder("colliding_gen_closure", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 0L)
            ret(r)
        }.build()

        @Suppress("UNCHECKED_CAST")
        val closures = interpreter.execute(outerFirst) as List<Any?>
        interpreter.compileFunction(collidingReplacement)
        interpreter.compileFunction(collidingGenReplacement)

        // Calling closures now hits executeFunction's uncompiled fallback (lines 151-174 in DynamoInterpreter)!
        @Suppress("UNCHECKED_CAST")
        val closureRes1 = hooks.callDynamic(closures[0], null, emptyArray()) as List<Any?>
        @Suppress("UNCHECKED_CAST")
        val closureRes2 = hooks.callDynamic(closures[0], null, emptyArray()) as List<Any?>
        expect(closureRes1[0]).toBe(closureRes2[0])
        expect(closureRes1[1]).toBe(closureRes2[1])
        expect(closureRes1[2]).toBe(closureRes2[2])

        val genFromClosure = hooks.callDynamic(closures[1], null, emptyArray()) as DynamoGenerator
        expect(genFromClosure.step().value).toBe(55L)
    }

    it("exercisesNestedFinallyCatchToFinallyAndThrowInFinally") {
        val hooks = CovInterpreterHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        // 1. Nested try-finally with RETURN_VOID finally blocks, JUMP across both, RETURN across both, and catch->finally
        val nestedFn = DynamoIrBuilder(
            "nested_finally",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rMode = allocReg(DynamoType.I64)
            val rCmpVal = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)

            val bEntry = createBlock("entry")
            val bD1 = createBlock("d1")
            val bD2 = createBlock("d2")
            val bD3 = createBlock("d3")
            val bInnerTryJump = createBlock("inner_try_jump")
            val bInnerTryRet = createBlock("inner_try_ret")
            val bInnerTryThrow = createBlock("inner_try_throw")
            val bInnerCatch = createBlock("inner_catch")
            val bInnerFinally = createBlock("inner_finally")
            val bOuterFinally = createBlock("outer_finally")
            val bAfterAll = createBlock("after_all")
            val bOuterCatch = createBlock("outer_catch")

            switchToBlock(bEntry)
            loadParam(rMode, 0)
            constI64(rCmpVal, 0L)
            cmpI64(rCond, rMode, rCmpVal, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bInnerTryJump, bD1)

            switchToBlock(bD1)
            constI64(rCmpVal, 1L)
            cmpI64(rCond, rMode, rCmpVal, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bInnerTryRet, bD2)

            switchToBlock(bD2)
            constI64(rCmpVal, 2L)
            cmpI64(rCond, rMode, rCmpVal, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bInnerTryThrow, bD3)

            switchToBlock(bD3)
            constI64(rCmpVal, 3L)
            cmpI64(rCond, rMode, rCmpVal, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bInnerCatch, bAfterAll)

            switchToBlock(bInnerTryJump)
            jump(bAfterAll) // exits BOTH inner and outer try regions!

            switchToBlock(bInnerTryRet)
            constI64(rOut, 77L)
            ret(rOut) // returns through BOTH inner and outer finally blocks!

            switchToBlock(bInnerTryThrow)
            constI64(rErr, 500L) // Long -> misses inner catch ("String"), runs inner finally, caught by outer catch
            throwEx(rErr)

            switchToBlock(bInnerCatch)
            catchException(rErr)
            constStr(rErr, "catch_rethrow")
            throwEx(rErr) // throw from catchBlock -> runs inner finally -> caught by outer catch or propagates

            switchToBlock(bInnerFinally)
            defineEnv("inner_fin", rMode)
            retVoid() // RETURN_VOID ends finally and resumes PendingFinally!

            switchToBlock(bOuterFinally)
            defineEnv("outer_fin", rMode)
            jump(bAfterAll)

            switchToBlock(bAfterAll)
            constI64(rOut, 888L)
            ret(rOut)

            switchToBlock(bOuterCatch)
            catchException(rErr)
            ret(rErr)

            // Inner region covers bInnerTryJump..bInnerTryThrow
            addTryRegion(
                tryStartBlock = bInnerTryJump,
                tryEndBlock = bInnerTryThrow,
                catchBlock = bInnerCatch,
                finallyBlock = bInnerFinally,
                catchReg = rErr,
                catchTypeFqn = "String"
            )
            // Outer region covers bInnerTryJump..bInnerFinally
            addTryRegion(
                tryStartBlock = bInnerTryJump,
                tryEndBlock = bInnerFinally,
                catchBlock = bOuterCatch,
                finallyBlock = bOuterFinally,
                catchReg = rErr,
                catchTypeFqn = null
            )
        }.build()
        verifier.verify(nestedFn)

        // Mode 0: jump exits both inner and outer -> both finally blocks run -> returns 888L
        hooks.defineEnv("inner_fin", -1L)
        hooks.defineEnv("outer_fin", -1L)
        expect(interpreter.execute(nestedFn, arrayOf(0L))).toBe(888L)
        expect(hooks.loadEnv("inner_fin")).toBe(0L)
        expect(hooks.loadEnv("outer_fin")).toBe(0L)

        // Mode 1: return inside inner try -> both finally blocks run -> returns 77L
        hooks.defineEnv("inner_fin", -1L)
        hooks.defineEnv("outer_fin", -1L)
        expect(interpreter.execute(nestedFn, arrayOf(1L))).toBe(77L)
        expect(hooks.loadEnv("inner_fin")).toBe(1L)
        expect(hooks.loadEnv("outer_fin")).toBe(1L)

        // Mode 2: unmatched throw inside inner try -> inner finally runs -> outer catch catches 500L
        hooks.defineEnv("inner_fin", -1L)
        expect(interpreter.execute(nestedFn, arrayOf(2L))).toBe(500L)
        expect(hooks.loadEnv("inner_fin")).toBe(2L)

        // 2. Single-block catchBlock exiting via JUMP (skipping finally), RETURN, and THROW -> all run finallyBlock!
        fun buildCatchExitCase(caseId: String, exitMode: String): DynamoFunctionDecl = DynamoIrBuilder(
            caseId,
            returnType = DynamoType.I64
        ).apply {
            val rErr = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I64)
            val rTag = allocReg(DynamoType.Str)
            val bTry = createBlock("try_blk")
            val bCatch = createBlock("catch_blk")
            val bFinally = createBlock("finally_blk")
            val bAfter = createBlock("after_blk")

            switchToBlock(bTry)
            constStr(rErr, "err")
            throwEx(rErr)

            switchToBlock(bCatch)
            catchException(rErr)
            when (exitMode) {
                "jump" -> jump(bAfter)
                "ret" -> {
                    constI64(rOut, 44L)
                    ret(rOut)
                }
                else -> {
                    constStr(rErr, "rethrow_from_catch")
                    throwEx(rErr)
                }
            }

            switchToBlock(bFinally)
            constStr(rTag, exitMode)
            defineEnv("catch_fin_ran", rTag)
            jump(bAfter)

            switchToBlock(bAfter)
            constI64(rOut, 55L)
            ret(rOut)

            addTryRegion(bTry, bTry, catchBlock = bCatch, finallyBlock = bFinally, catchReg = rErr)
        }.build().also { verifier.verify(it) }

        hooks.defineEnv("catch_fin_ran", "")
        expect(interpreter.execute(buildCatchExitCase("catch_jump_fin", "jump"))).toBe(55L)
        expect(hooks.loadEnv("catch_fin_ran")).toBe("jump")

        hooks.defineEnv("catch_fin_ran", "")
        expect(interpreter.execute(buildCatchExitCase("catch_ret_fin", "ret"))).toBe(44L)
        expect(hooks.loadEnv("catch_fin_ran")).toBe("ret")

        hooks.defineEnv("catch_fin_ran", "")
        var rethrowEx: DynamoException? = null
        try {
            interpreter.execute(buildCatchExitCase("catch_throw_fin", "throw"))
        } catch (e: DynamoException) {
            rethrowEx = e
        }
        expect(rethrowEx).toBeNotNull()
        expect(rethrowEx!!.payload).toBe("rethrow_from_catch")
        expect(hooks.loadEnv("catch_fin_ran")).toBe("throw")

        // 3. Nested finallyBlock executing explicit RETURN while inside outer try-finally
        val nestedFinOverride = DynamoIrBuilder("nested_fin_override", returnType = DynamoType.I64).apply {
            val rOut = allocReg(DynamoType.I64)
            val rFlag = allocReg(DynamoType.Bool)
            val bTry = createBlock("inner_try")
            val bInnerFin = createBlock("inner_fin")
            val bOuterFin = createBlock("outer_fin")
            val bAfter = createBlock("after")

            switchToBlock(bTry)
            constI64(rOut, 1L)
            ret(rOut)

            switchToBlock(bInnerFin)
            constI64(rOut, 99L)
            ret(rOut)

            switchToBlock(bOuterFin)
            constBool(rFlag, true)
            defineEnv("outer_override_ran", rFlag)
            jump(bAfter)

            switchToBlock(bAfter)
            constI64(rOut, 0L)
            ret(rOut)

            addTryRegion(bTry, bTry, catchBlock = bInnerFin, finallyBlock = bInnerFin)
            addTryRegion(bTry, bInnerFin, catchBlock = bOuterFin, finallyBlock = bOuterFin)
        }.build()
        verifier.verify(nestedFinOverride)
        hooks.defineEnv("outer_override_ran", false)
        expect(interpreter.execute(nestedFinOverride)).toBe(99L)
        expect(hooks.loadEnv("outer_override_ran")).toBe(true)

        // 4. Direct single-block THROW and runtime ArithmeticException inside finallyBlock
        val finExplicitThrowFn = DynamoIrBuilder("fin_explicit_throw_fn", returnType = DynamoType.I64).apply {
            val rOut = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Str)
            val bTry = createBlock("try_blk")
            val bFinally = createBlock("finally_blk")

            switchToBlock(bTry)
            constI64(rOut, 1L)
            ret(rOut)

            switchToBlock(bFinally)
            constStr(rErr, "fin_explicit_throw")
            throwEx(rErr)

            addTryRegion(bTry, bTry, catchBlock = bFinally, finallyBlock = bFinally)
        }.build()
        verifier.verify(finExplicitThrowFn)
        var finThrowEx: DynamoException? = null
        try {
            interpreter.execute(finExplicitThrowFn)
        } catch (e: DynamoException) {
            finThrowEx = e
        }
        expect(finThrowEx).toBeNotNull()
        expect(finThrowEx!!.payload).toBe("fin_explicit_throw")

        val finRuntimeErrFn = DynamoIrBuilder("fin_runtime_err_fn", returnType = DynamoType.I64).apply {
            val rTen = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val bTry = createBlock("try_blk")
            val bFinally = createBlock("finally_blk")

            switchToBlock(bTry)
            constI64(rOut, 1L)
            ret(rOut)

            switchToBlock(bFinally)
            constI64(rTen, 10L)
            constI64(rZero, 0L)
            divI64(rOut, rTen, rZero)
            ret(rOut)

            addTryRegion(bTry, bTry, catchBlock = bFinally, finallyBlock = bFinally)
        }.build()
        verifier.verify(finRuntimeErrFn)
        expect {
            interpreter.execute(finRuntimeErrFn)
        }.toThrow(ArithmeticException::class)

        // Direct uncaught ArithmeticException (non-DynamoException attachStackTraceIfNeeded branch)
        val rawDivZero = DynamoIrBuilder("raw_div_zero", returnType = DynamoType.I64).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            constI64(rA, 10L)
            constI64(rB, 0L)
            divI64(rA, rA, rB)
            ret(rA)
        }.build()
        expect {
            interpreter.execute(rawDivZero)
        }.toThrow(ArithmeticException::class)
        expect(interpreter.findCompiledFunction("raw_div_zero")).toBeNotNull()

        val rawRemZero = DynamoIrBuilder("raw_rem_zero", returnType = DynamoType.I64).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            constI64(rA, 10L)
            constI64(rB, 0L)
            remI64(rA, rA, rB)
            ret(rA)
        }.build()
        expect {
            interpreter.execute(rawRemZero)
        }.toThrow(ArithmeticException::class)

        // Generator via compileFunction + O3 compileFunction cache hit
        val genFn = DynamoIrBuilder("cov_gen", returnType = DynamoType.Dynamic, isGenerator = true).apply {
            val rV = allocReg(DynamoType.I64)
            val rUnused = allocReg(DynamoType.Dynamic)
            constI64(rV, 12L)
            yieldValue(rUnused, rV)
            ret(rV)
        }.build()
        val compiledGen = interpreter.compileFunction(genFn)
        val genInst = compiledGen.invoke() as DynamoGenerator
        expect(genInst.step().value).toBe(12L)

        val o3Interp = DynamoInterpreter(hooks)
        val o3Fn = DynamoIrBuilder("o3_cached", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 7L)
            ret(r)
        }.build()
        expect(o3Interp.compileFunction(o3Fn)).toBe(o3Interp.compileFunction(o3Fn))
    }

    it("exercisesRemainingInterpreterAndFrameFallbackPaths") {
        val hooks = CovInterpreterHooks()
        val freshInterpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        // 1. compileFunction registers unique name into globalFunctionRegistry (DynamoInterpreter line 82)
        val uniqueFn = DynamoIrBuilder("unique_id", name = "unique_name", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 11L)
            ret(r)
        }.build()
        freshInterpreter.compileFunction(uniqueFn)
        expect(freshInterpreter.findCompiledFunction("unique_name")).toBeNotNull()

        // 2. O0 NOP, BOX(typeArg=null), DYN_TO_BOOL, ALLOC_CELL/STORE_CELL/LOAD_CELL, evalCondition(Dynamic), readF64(Dynamic)
        val o0MiscFn = DynamoIrBuilder(
            "o0_misc",
            params = listOf(DynamoParamDecl("dynVal", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rDyn = allocReg(DynamoType.Dynamic)
            val rBool = allocReg(DynamoType.Bool)
            val rBox = allocReg(DynamoType.Dynamic)
            val rCell = allocReg(DynamoType.Dynamic)
            val rLoaded = allocReg(DynamoType.Dynamic)
            val rF64 = allocReg(DynamoType.F64)
            val rTwo = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.Dynamic)

            val bEntry = createBlock("entry")
            val bTrue = createBlock("is_true")
            val bFalse = createBlock("is_false")

            switchToBlock(bEntry)
            nop()
            loadParam(rDyn, 0)
            box(rBox, rDyn, null)
            dynUnary(DynamoOpcode.DYN_TO_BOOL, rBool, rBox)
            allocCell(rCell, rBox)
            storeCell(rCell, rDyn)
            loadCell(rLoaded, rCell)
            constF64(rTwo, 2.0)
            addF64(rF64, rLoaded, rTwo) // readF64 on Dynamic objRegs
            branchIfTrue(rLoaded, bTrue, bFalse) // evalCondition on Dynamic objRegs

            switchToBlock(bTrue)
            newArray(rOut, intArrayOf(rBool, rF64))
            ret(rOut)

            switchToBlock(bFalse)
            ret(rBool)
        }.build()
        verifier.verify(o0MiscFn)
        @Suppress("UNCHECKED_CAST")
        val miscRes = freshInterpreter.execute(o0MiscFn, arrayOf("3.5")) as List<Any?>
        expect(miscRes[0]).toBe(true)
        expect(miscRes[1]).toBe(5.5)
        expect(freshInterpreter.execute(o0MiscFn, arrayOf(""))).toBe(false)

        // 3. MAKE_CLOSURE resolving sibling in functionLookup (line 591) & missing closure throwing (line 593)
        val siblingTarget = DynamoIrBuilder("sib_target", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 88L)
            ret(r)
        }.build()
        val siblingCaller = DynamoIrBuilder("sib_caller", returnType = DynamoType.I64).apply {
            val rCls = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.I64)
            makeClosure(rCls, "sib_target")
            callDynamic(rRes, rCls)
            ret(rRes)
        }.build()
        val sibMod = freshInterpreter.compileModule(
            DynamoModule("sib_mod", functions = listOf(siblingTarget, siblingCaller))
        )
        expect(sibMod.invokeFunction("sib_caller")).toBe(88L)

        val missingClosureFn = DynamoIrBuilder("missing_closure_caller", returnType = DynamoType.Void).apply {
            val rCls = allocReg(DynamoType.Dynamic)
            makeClosure(rCls, "does_not_exist")
            retVoid()
        }.build()
        expect {
            freshInterpreter.execute(missingClosureFn)
        }.toThrow(DynamoException::class)

        // 4. GUARD_TYPE without typeArg throws DynamoException
        val badGuardFn = DynamoFunctionDecl(
            id = "bad_guard",
            name = "bad_guard",
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    label = "entry",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.CONST_I64, dst = 0, immLong = 1L),
                        DynamoInstruction(
                            DynamoOpcode.GUARD_TYPE,
                            srcA = 0,
                            targetBlock = 0,
                            falseBlock = 0,
                            typeArg = null
                        )
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.I64)
        )
        expect {
            freshInterpreter.execute(badGuardFn)
        }.toThrow(DynamoException::class)

        // 5. Pure try-finally (catchBlock == finallyBlock) throwing from try: both without and with CATCH_EXCEPTION (lines 972-976)
        val pureFinallyThrowFn = DynamoIrBuilder("pure_fin_throw", returnType = DynamoType.Void).apply {
            val rErr = allocReg(DynamoType.Str)
            val rFlag = allocReg(DynamoType.Bool)
            val bTry = createBlock("try_blk")
            val bFinally = createBlock("fin_blk")
            val bAfter = createBlock("after_blk")

            switchToBlock(bTry)
            constStr(rErr, "pure_fin_err")
            throwEx(rErr)

            switchToBlock(bFinally)
            constBool(rFlag, true)
            defineEnv("pure_fin_executed", rFlag)
            jump(bAfter)

            switchToBlock(bAfter)
            retVoid()

            addTryRegion(bTry, bTry, catchBlock = bFinally, finallyBlock = bFinally)
        }.build()
        verifier.verify(pureFinallyThrowFn)
        freshInterpreter.hooks.defineEnv("pure_fin_executed", false)
        var pureEx: DynamoException? = null
        try {
            freshInterpreter.execute(pureFinallyThrowFn)
        } catch (e: DynamoException) {
            pureEx = e
        }
        expect(pureEx).toBeNotNull()
        expect(pureEx!!.payload).toBe("pure_fin_err")
        expect(freshInterpreter.hooks.loadEnv("pure_fin_executed")).toBe(true)

        val catchSameBlockAsFinFn = DynamoIrBuilder("catch_same_as_fin", returnType = DynamoType.Dynamic).apply {
            val rErr = allocReg(DynamoType.Dynamic)
            val bTry = createBlock("try_blk")
            val bCatchFin = createBlock("catch_fin_blk")

            switchToBlock(bTry)
            constStr(rErr, "caught_in_same")
            throwEx(rErr)

            switchToBlock(bCatchFin)
            catchException(rErr)
            ret(rErr)

            addTryRegion(bTry, bTry, catchBlock = bCatchFin, finallyBlock = bCatchFin, catchReg = rErr)
        }.build()
        verifier.verify(catchSameBlockAsFinFn)
        expect(freshInterpreter.execute(catchSameBlockAsFinFn)).toBe("caught_in_same")

        // 6. Trigger executeFunction uncompiled fallback (DynamoInterpreter 151-174) + local precompiled caches (Frame 205-239)
        val rxDesc = DynamoRegexDescriptor("k+", "i", DynamoRegexDialect.ECMASCRIPT)
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%d")
        val artDesc = DynamoPrecompiledArtifactDescriptor("k", "v", payload = mapOf("x" to 1))

        val uncompiledLoopBody = DynamoFunctionDecl(
            id = "ext_closure_id",
            name = "ext_closure_v1",
            returnType = DynamoType.Dynamic,
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    label = "entry",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.CONST_I64, dst = 0, immLong = 0L),
                        DynamoInstruction(DynamoOpcode.CONST_I64, dst = 1, immLong = 1L),
                        DynamoInstruction(DynamoOpcode.CONST_I64, dst = 2, immLong = 2L),
                        DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 1)
                    )
                ),
                DynamoBasicBlock(
                    id = 1,
                    label = "loop",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = 3, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = 4, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = 5, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.ADD_I64, dst = 0, srcA = 0, srcB = 1),
                        DynamoInstruction(
                            DynamoOpcode.CMP_I64,
                            dst = 6,
                            srcA = 0,
                            srcB = 2,
                            predicate = DynamoCmpPredicate.LT
                        ),
                        DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 6, targetBlock = 1, falseBlock = 2)
                    )
                ),
                DynamoBasicBlock(
                    id = 2,
                    label = "exit",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.NEW_ARRAY, dst = 7, argRegs = intArrayOf(3, 4, 5)),
                        DynamoInstruction(DynamoOpcode.RETURN, srcA = 7)
                    )
                )
            ),
            registerCount = 8,
            registerTypes = listOf(
                DynamoType.I64,
                DynamoType.I64,
                DynamoType.I64,
                DynamoType.Dynamic,
                DynamoType.Dynamic,
                DynamoType.Dynamic,
                DynamoType.Bool,
                DynamoType.Dynamic
            ),
            constantPool = DynamoConstantPool(
                regexDescriptors = arrayOf(rxDesc),
                formatTemplates = arrayOf(fmtDesc),
                precompiledArtifacts = arrayOf(artDesc)
            )
        )
        val extGenV1 = DynamoIrBuilder("ext_gen_id", name = "ext_gen_v1", returnType = DynamoType.Dynamic, isGenerator = true).apply {
            val r = allocReg(DynamoType.I64)
            val rU = allocReg(DynamoType.Dynamic)
            constI64(r, 33L)
            yieldValue(rU, r)
            ret(r)
        }.build()

        freshInterpreter.compileFunction(uncompiledLoopBody)
        freshInterpreter.compileFunction(extGenV1)

        // Step B: compile outer module with NO reference to ext_closure_id/ext_gen_id in its functionLookup
        val outerDispatcher = DynamoIrBuilder("outer_disp", returnType = DynamoType.Dynamic).apply {
            val rA = allocReg(DynamoType.Dynamic)
            val rB = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            makeClosure(rA, "ext_closure_id")
            makeClosure(rB, "ext_gen_id")
            newArray(rOut, intArrayOf(rA, rB))
            ret(rOut)
        }.build()
        val dispMod = freshInterpreter.compileModule(DynamoModule("disp_mod", functions = listOf(outerDispatcher)))
        @Suppress("UNCHECKED_CAST")
        val capturedClosures = dispMod.invokeFunction("outer_disp") as List<Any?>

        // Step C: overwrite globalFunctionRegistry entries with V2 declarations so executeFunction sees compiled.declaration !== fn
        freshInterpreter.compileFunction(
            DynamoIrBuilder("ext_closure_id", name = "ext_closure_v2", returnType = DynamoType.I64).apply {
                val r = allocReg(DynamoType.I64)
                constI64(r, 0L)
                ret(r)
            }.build()
        )
        freshInterpreter.compileFunction(
            DynamoIrBuilder("ext_gen_id", name = "ext_gen_v2", returnType = DynamoType.I64).apply {
                val r = allocReg(DynamoType.I64)
                constI64(r, 0L)
                ret(r)
            }.build()
        )

        @Suppress("UNCHECKED_CAST")
        val extRes = hooks.callDynamic(capturedClosures[0], null, emptyArray()) as List<Any?>
        expect(extRes[0]).toEqual(rxDesc)
        expect(extRes[1]).toEqual(fmtDesc)
        expect(extRes[2]).toEqual(mapOf<String, Any?>("x" to 1))

        val extGenInst = hooks.callDynamic(capturedClosures[1], null, emptyArray()) as DynamoGenerator
        expect(extGenInst.step().value).toBe(33L)

        // 7. Direct default-argument runUntilYieldOrReturn() call (DynamoExecutionFrame line 110)
        val directFrame = DynamoExecutionFrame(
            fn = uniqueFn,
            args = emptyArray(),
            receiver = null,
            captures = emptyArray(),
            hooks = hooks,
            stats = freshInterpreter.stats,
            icSlots = emptyList(),
            interpreter = freshInterpreter,
            functionLookup = emptyMap(),
            interpretedFunction = null
        )
        expect(directFrame.runUntilYieldOrReturn()).toBe(false)
        expect(directFrame.returnValue).toBe(11L)
    }
}
