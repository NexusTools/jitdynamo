package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoCfgSimplifierPass
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoConstantPrecomputerPass
import com.nexustools.jitdynamo.ir.opt.DynamoDevirtualizerPass
import com.nexustools.jitdynamo.ir.opt.DynamoEffectAnalyzer
import com.nexustools.jitdynamo.ir.opt.DynamoEscapeAnalysisPass
import com.nexustools.jitdynamo.ir.opt.DynamoFunctionInlinerPass
import com.nexustools.jitdynamo.ir.opt.DynamoGvnCsePass
import com.nexustools.jitdynamo.ir.opt.DynamoIpsccpPass
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoLicmPass
import com.nexustools.jitdynamo.ir.opt.DynamoModuleDcePass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.ir.opt.DynamoTailCallOptimizerPass
import com.nexustools.jitdynamo.ir.opt.DynamoTypeSpecializerPass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DynamoOptimizationPipelineTest {
    private val verifier = DynamoIrVerifier()

    @Test
    fun inlinesSmallAndLoopHotHelperFunctionsAndVerifies() {
        val helperBuilder = DynamoIrBuilder(
            id = "add_one",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val hx = helperBuilder.allocReg(DynamoType.I64)
        val h1 = helperBuilder.allocReg(DynamoType.I64)
        val hRes = helperBuilder.allocReg(DynamoType.I64)
        helperBuilder.loadParam(hx, 0)
        helperBuilder.constI64(h1, 1L)
        helperBuilder.addI64(hRes, hx, h1)
        helperBuilder.ret(hRes)
        val helperFn = helperBuilder.build()

        // Medium helper (45 instructions) > 35 default threshold, <= 80 hot-loop/single-callsite threshold
        val hotHelperBuilder = DynamoIrBuilder(
            id = "hot_mix",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val mx = hotHelperBuilder.allocReg(DynamoType.I64)
        val mc = hotHelperBuilder.allocReg(DynamoType.I64)
        val mAcc = hotHelperBuilder.allocReg(DynamoType.I64)
        hotHelperBuilder.loadParam(mx, 0)
        hotHelperBuilder.constI64(mc, 3L)
        hotHelperBuilder.move(mAcc, mx)
        repeat(42) {
            hotHelperBuilder.xorI64(mAcc, mAcc, mc)
        }
        hotHelperBuilder.ret(mAcc)
        val hotHelperFn = hotHelperBuilder.build()

        val mainBuilder = DynamoIrBuilder(
            id = "main_fn",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rN = mainBuilder.allocReg(DynamoType.I64)
        val rI = mainBuilder.allocReg(DynamoType.I64)
        val rAcc = mainBuilder.allocReg(DynamoType.I64)
        val rOne = mainBuilder.allocReg(DynamoType.I64)
        val rCmp = mainBuilder.allocReg(DynamoType.Bool)
        val rTmp1 = mainBuilder.allocReg(DynamoType.I64)
        val rTmp2 = mainBuilder.allocReg(DynamoType.I64)

        val bEntry = mainBuilder.createBlock("entry")
        val bHead = mainBuilder.createBlock("loop_head")
        val bBody = mainBuilder.createBlock("loop_body")
        val bExit = mainBuilder.createBlock("exit")

        mainBuilder.switchToBlock(bEntry)
        mainBuilder.loadParam(rN, 0)
        mainBuilder.constI64(rI, 0L)
        mainBuilder.constI64(rAcc, 0L)
        mainBuilder.constI64(rOne, 1L)
        mainBuilder.jump(bHead)

        mainBuilder.switchToBlock(bHead)
        mainBuilder.cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
        mainBuilder.branchIfTrue(rCmp, bBody, bExit)

        mainBuilder.switchToBlock(bBody)
        mainBuilder.callDirect(rTmp1, "add_one", intArrayOf(rAcc))
        mainBuilder.callDirect(rTmp2, "hot_mix", intArrayOf(rTmp1))
        mainBuilder.move(rAcc, rTmp2)
        mainBuilder.addI64(rI, rI, rOne)
        mainBuilder.jump(bHead)

        mainBuilder.switchToBlock(bExit)
        mainBuilder.ret(rAcc)

        val module = DynamoModule(
            name = "inline_mod",
            functions = listOf(
                helperFn,
                hotHelperFn,
                mainBuilder.build().copy(isExported = true)
            ),
            exports = listOf("main_fn")
        )

        val afterEffects = DynamoEffectAnalyzer().analyzeModule(module)
        val inlined = DynamoFunctionInlinerPass().runModule(afterEffects)
        verifier.verifyModule(inlined)

        val mainOpt = inlined.functions.first { it.id == "main_fn" }
        val remainingCalls = mainOpt.blocks.sumOf { b ->
            b.instructions.count { it.opcode == DynamoOpcode.CALL_DIRECT }
        }
        assertEquals(0, remainingCalls, "Both small and loop-hot helpers should be inlined")
    }

    @Test
    fun ipsccpPropagatesInterproceduralAndStringNullConstantsAcrossBranchesAndLoops() {
        val internalHelper = DynamoIrBuilder(
            id = "internal_const_helper",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool), DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rFlag = allocReg(DynamoType.Bool)
            val rX = allocReg(DynamoType.I64)
            val rAdd = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bThen = createBlock("then")
            val bElse = createBlock("else")
            switchToBlock(b0)
            loadParam(rFlag, 0)
            loadParam(rX, 1)
            branchIfTrue(rFlag, bThen, bElse)
            switchToBlock(bThen)
            constI64(rAdd, 10L)
            addI64(rRes, rX, rAdd)
            ret(rRes)
            switchToBlock(bElse)
            constI64(rRes, -999L)
            ret(rRes)
        }.build().copy(isExported = false, visibility = DynamoVisibility.INTERNAL)

        val caller = DynamoIrBuilder(
            id = "entry_fn",
            returnType = DynamoType.I64
        ).apply {
            val rTrue = allocReg(DynamoType.Bool)
            val r32 = allocReg(DynamoType.I64)
            val rNull = allocReg(DynamoType.Dynamic)
            val rStr = allocReg(DynamoType.Str)
            val rCall = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rLimit = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rInv = allocReg(DynamoType.I64)

            val b0 = createBlock("b0")
            val bNullDead = createBlock("null_dead")
            val bLoopPrep = createBlock("loop_prep")
            val bHead = createBlock("head")
            val bBody = createBlock("body")
            val bDone = createBlock("done")

            switchToBlock(b0)
            constBool(rTrue, true)
            constI64(r32, 32L)
            constNull(rNull)
            constStr(rStr, "ok")
            callDirect(rCall, "internal_const_helper", intArrayOf(rTrue, r32))
            // Null is falsy -> always jumps to bLoopPrep
            branchIfTrue(rNull, bNullDead, bLoopPrep)

            switchToBlock(bNullDead)
            constI64(rZero, -777L)
            ret(rZero)

            switchToBlock(bLoopPrep)
            constI64(rI, 0L)
            constI64(rLimit, 3L)
            constI64(rOne, 1L)
            move(rInv, rCall)
            jump(bHead)

            switchToBlock(bHead)
            cmpI64(rCmp, rI, rLimit, DynamoCmpPredicate.LT)
            branchIfTrue(rCmp, bBody, bDone)

            switchToBlock(bBody)
            addI64(rI, rI, rOne)
            jump(bHead)

            switchToBlock(bDone)
            ret(rInv)
        }.build().copy(isExported = true, visibility = DynamoVisibility.PUBLIC)

        val module = DynamoModule(
            name = "ipsccp_mod",
            functions = listOf(internalHelper, caller),
            exports = listOf("entry_fn")
        )
        val analyzed = DynamoEffectAnalyzer().analyzeModule(module)
        val afterIpsccp = DynamoCfgSimplifierPass().runModule(DynamoIpsccpPass().runModule(analyzed))
        verifier.verifyModule(afterIpsccp)

        val optCaller = afterIpsccp.functions.first { it.id == "entry_fn" }
        // Loop-invariant rInv should remain constant 42 across the back-edge!
        assertTrue(optCaller.blocks.any { b ->
            b.instructions.any { it.opcode == DynamoOpcode.CONST_I64 && it.immLong == 42L }
        })
        // Null dead branch should have been eliminated.
        assertFalse(optCaller.blocks.any { b ->
            b.instructions.any { it.opcode == DynamoOpcode.CONST_I64 && it.immLong == -777L }
        })
    }

    @Test
    fun precomputesPureFunctionsIntrinsicsAndStrConcatN() {
        val registry = DynamoPureIntrinsicRegistry().registerPure("custom.triple") { _, args ->
            val v = (args.firstOrNull() as? Number)?.toLong() ?: return@registerPure DynamoConstantEvalResult.Leave
            DynamoConstantEvalResult.Value(v * 3L)
        }

        // Pure recursive factorial function
        val factFn = DynamoIrBuilder(
            id = "fact",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rSub = allocReg(DynamoType.I64)
            val rRec = allocReg(DynamoType.I64)
            val rMul = allocReg(DynamoType.I64)

            val b0 = createBlock("entry")
            val bBase = createBlock("base")
            val bRec = createBlock("rec")

            switchToBlock(b0)
            loadParam(rN, 0)
            constI64(rOne, 1L)
            cmpI64(rCmp, rN, rOne, DynamoCmpPredicate.LE)
            branchIfTrue(rCmp, bBase, bRec)

            switchToBlock(bBase)
            ret(rOne)

            switchToBlock(bRec)
            subI64(rSub, rN, rOne)
            callDirect(rRec, "fact", intArrayOf(rSub))
            mulI64(rMul, rN, rRec)
            ret(rMul)
        }.build().copy(isExported = true)

        val driver = DynamoIrBuilder(
            id = "driver",
            params = listOf(DynamoParamDecl("dynName", DynamoType.Str)),
            returnType = DynamoType.Str
        ).apply {
            val rDyn = allocReg(DynamoType.Str)
            val r5 = allocReg(DynamoType.I64)
            val rFact = allocReg(DynamoType.I64)
            val rTripled = allocReg(DynamoType.I64)
            val rHello = allocReg(DynamoType.Str)
            val rUpper = allocReg(DynamoType.Str)
            val rSpace = allocReg(DynamoType.Str)
            val rBang = allocReg(DynamoType.Str)
            val rAllConstConcat = allocReg(DynamoType.Str)
            val rMixedConcat = allocReg(DynamoType.Str)
            val rSinkStr = allocReg(DynamoType.Str)
            val rByteLen = allocReg(DynamoType.I64)

            loadParam(rDyn, 0)
            constI64(r5, 5L)
            callDirect(rFact, "fact", intArrayOf(r5)) // 120
            callDirect(rTripled, "custom.triple", intArrayOf(rFact)) // 360
            constStr(rHello, "hello")
            callDirect(rUpper, "str.toUpperCase", intArrayOf(rHello)) // "HELLO"
            constStr(rSpace, " ")
            constStr(rBang, "!")
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rAllConstConcat, argRegs = intArrayOf(rUpper, rSpace, rTripled)))
            // Mixed concat with adjacent constant segments (rAllConstConcat + rBang) around dynamic rDyn
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rMixedConcat, argRegs = intArrayOf(rDyn, rAllConstConcat, rBang)))
            constStr(rSinkStr, "utf8-data")
            callDirect(rByteLen, "bytes.length", intArrayOf(rSinkStr))
            ret(rMixedConcat)
        }.build().copy(isExported = true)

        val mod = DynamoModule(name = "ctfe_mod", functions = listOf(factFn, driver), exports = listOf("fact", "driver"))
        val effectsMod = DynamoEffectAnalyzer(registry).analyzeModule(mod)
        assertTrue(effectsMod.functions.first { it.id == "fact" }.effects.isPure)

        val precompMod = DynamoConstantPrecomputerPass(registry).runModule(effectsMod)
        verifier.verifyModule(precompMod)

        val optDriver = precompMod.functions.first { it.id == "driver" }
        val instrs = optDriver.blocks[0].instructions
        // CTFE should have precomputed 360 and "HELLO 360!"
        assertTrue(optDriver.constantPool.strings.contains("HELLO 360!"))
        assertTrue(optDriver.constantPool.strings.contains("HELLO 360"))
        // CONST_STR("utf8-data") consumed by bytes.length should promote to CONST_BYTES
        assertTrue(instrs.any { it.opcode == DynamoOpcode.CONST_BYTES })
        assertFalse(instrs.any {
            it.opcode == DynamoOpcode.CALL_DIRECT &&
                optDriver.constantPool.symbols.getOrNull(it.symbolIndex) == "fact"
        })
    }

    @Test
    fun specializesDynArithmeticAndCancelsBoxUnboxAndGuards() {
        val builder = DynamoIrBuilder(
            id = "dyn_spec",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rA = builder.allocReg(DynamoType.I64)
        val rB = builder.allocReg(DynamoType.I64)
        val rBoxA = builder.allocReg(DynamoType.Dynamic)
        val rUnboxA = builder.allocReg(DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.Dynamic)
        val rFlag = builder.allocReg(DynamoType.Bool)
        val rBoxFlag = builder.allocReg(DynamoType.Dynamic)
        val rBoolOut = builder.allocReg(DynamoType.Bool)
        val rCastOut = builder.allocReg(DynamoType.I64)
        val rGuarded = builder.allocReg(DynamoType.I64)

        val b0 = builder.createBlock("entry")
        val bPass = builder.createBlock("pass")
        val bFail = builder.createBlock("fail")

        builder.switchToBlock(b0)
        builder.loadParam(rA, 0)
        builder.loadParam(rB, 1)
        builder.box(rBoxA, rA, DynamoType.I64)
        builder.unbox(rUnboxA, rBoxA, DynamoType.I64)
        builder.dynBinary(DynamoOpcode.DYN_ADD, rSum, rUnboxA, rB)
        builder.constBool(rFlag, true)
        builder.box(rBoxFlag, rFlag, DynamoType.Bool)
        builder.dynUnary(DynamoOpcode.DYN_TO_BOOL, rBoolOut, rBoxFlag)
        builder.dynCast(rCastOut, rBoxA, DynamoType.I64)
        builder.emit(
            DynamoInstruction(
                DynamoOpcode.GUARD_TYPE,
                dst = rGuarded,
                srcA = rCastOut,
                typeArg = DynamoType.I64,
                targetBlock = bPass,
                falseBlock = bFail
            )
        )

        builder.switchToBlock(bPass)
        builder.ret(rSum)

        builder.switchToBlock(bFail)
        builder.ret(rA)

        val mod = DynamoModule(name = "spec_mod", functions = listOf(builder.build().copy(isExported = true)))
        val specMod = DynamoCfgSimplifierPass().runModule(
            DynamoModuleDcePass().runModule(DynamoTypeSpecializerPass().runModule(mod))
        )
        verifier.verifyModule(specMod)

        val fn = specMod.functions[0]
        val allInstrs = fn.blocks.flatMap { it.instructions }
        assertTrue(allInstrs.any { it.opcode == DynamoOpcode.ADD_I64 })
        assertFalse(allInstrs.any { it.opcode == DynamoOpcode.DYN_ADD })
        assertFalse(allInstrs.any { it.opcode == DynamoOpcode.UNBOX })
        assertFalse(allInstrs.any { it.opcode == DynamoOpcode.DYN_TO_BOOL })
        assertFalse(allInstrs.any { it.opcode == DynamoOpcode.DYN_CAST })
        assertFalse(allInstrs.any { it.opcode == DynamoOpcode.GUARD_TYPE })
    }

    @Test
    fun devirtualizesFinalClassCallsAndIcPropertyAccesses() {
        val methodBuilder = DynamoIrBuilder(
            id = "Point.getX",
            returnType = DynamoType.I64
        )
        val rSelf = methodBuilder.allocReg(DynamoType.Ref("Point"))
        val rVal = methodBuilder.allocReg(DynamoType.I64)
        methodBuilder.loadThis(rSelf)
        methodBuilder.getField(rVal, rSelf, "x")
        methodBuilder.ret(rVal)

        val pointClass = DynamoClassDecl(
            name = "Point",
            modifiers = setOf(DynamoModifier.FINAL),
            fields = listOf(DynamoFieldDecl("x", DynamoType.I64)),
            methods = listOf(DynamoMethodDecl("getX", DynamoVisibility.PUBLIC, setOf(DynamoModifier.FINAL), methodBuilder.build()))
        )

        val callerBuilder = DynamoIrBuilder(
            id = "usePoint",
            params = listOf(DynamoParamDecl("p", DynamoType.Ref("Point"))),
            returnType = DynamoType.I64
        )
        val rP = callerBuilder.allocReg(DynamoType.Ref("Point"))
        val r99 = callerBuilder.allocReg(DynamoType.I64)
        val rField = callerBuilder.allocReg(DynamoType.I64)
        val rRes = callerBuilder.allocReg(DynamoType.I64)
        callerBuilder.loadParam(rP, 0)
        callerBuilder.constI64(r99, 99L)
        callerBuilder.setPropIc(rP, "x", r99)
        callerBuilder.getPropIc(rField, rP, "x")
        callerBuilder.callVirtual(rRes, rP, "getX")
        callerBuilder.addI64(rRes, rRes, rField)
        callerBuilder.ret(rRes)

        val mod = DynamoModule(
            name = "devirt_mod",
            classes = listOf(pointClass),
            functions = listOf(callerBuilder.build().copy(isExported = true)),
            exports = listOf("usePoint")
        )
        val devirt = DynamoDevirtualizerPass().runModule(mod)
        verifier.verifyModule(devirt)

        val callerOpt = devirt.functions.first { it.id == "usePoint" }
        val instrs = callerOpt.blocks[0].instructions
        assertFalse(instrs.any { it.opcode == DynamoOpcode.CALL_VIRTUAL })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.GET_PROP_IC })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.SET_PROP_IC })
        assertTrue(instrs.any { it.opcode == DynamoOpcode.CALL_DIRECT })
        assertTrue(instrs.any { it.opcode == DynamoOpcode.GET_FIELD })
        assertTrue(instrs.any { it.opcode == DynamoOpcode.SET_FIELD })
    }

    @Test
    fun gvnCseEliminatesDuplicatesAndReducesPowerOfTwoStrength() {
        val builder = DynamoIrBuilder(
            id = "gvn_sr",
            params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("y", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val rY = builder.allocReg(DynamoType.I64)
        val r8 = builder.allocReg(DynamoType.I64)
        val rScaled = builder.allocReg(DynamoType.I64)
        val rSum1 = builder.allocReg(DynamoType.I64)
        val rSum2 = builder.allocReg(DynamoType.I64)
        val rTotal = builder.allocReg(DynamoType.I64)

        builder.loadParam(rX, 0)
        builder.loadParam(rY, 1)
        builder.constI64(r8, 8L)
        builder.mulI64(rScaled, rX, r8) // x * 8 -> x << 3
        builder.addI64(rSum1, rScaled, rY)
        builder.addI64(rSum2, rY, rScaled) // commutative duplicate -> MOVE rSum2, rSum1
        builder.addI64(rTotal, rSum1, rSum2)
        builder.ret(rTotal)

        val opt = DynamoGvnCsePass().run(builder.build())
        verifier.verify(opt)

        val instrs = opt.blocks[0].instructions
        assertFalse(instrs.any { it.opcode == DynamoOpcode.MUL_I64 })
        assertTrue(instrs.any { it.opcode == DynamoOpcode.SHL_I64 })
        assertTrue(instrs.any { it.opcode == DynamoOpcode.CONST_I64 && it.immLong == 3L })
        assertTrue(instrs.any { it.opcode == DynamoOpcode.MOVE })
    }

    @Test
    fun licmHoistsLoopInvariantComputationIntoPreheader() {
        val builder = DynamoIrBuilder(
            id = "licm_fn",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rN = builder.allocReg(DynamoType.I64)
        val rA = builder.allocReg(DynamoType.I64)
        val rB = builder.allocReg(DynamoType.I64)
        val rI = builder.allocReg(DynamoType.I64)
        val rAcc = builder.allocReg(DynamoType.I64)
        val rOne = builder.allocReg(DynamoType.I64)
        val rCmp = builder.allocReg(DynamoType.Bool)
        val rInv = builder.allocReg(DynamoType.I64)

        val bEntry = builder.createBlock("entry")
        val bHead = builder.createBlock("head")
        val bBody = builder.createBlock("body")
        val bExit = builder.createBlock("exit")

        builder.switchToBlock(bEntry)
        builder.loadParam(rN, 0)
        builder.loadParam(rA, 1)
        builder.loadParam(rB, 2)
        builder.constI64(rI, 0L)
        builder.constI64(rAcc, 0L)
        builder.constI64(rOne, 1L)
        builder.jump(bHead)

        builder.switchToBlock(bHead)
        builder.cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
        builder.branchIfTrue(rCmp, bBody, bExit)

        builder.switchToBlock(bBody)
        builder.mulI64(rInv, rA, rB) // loop-invariant pure mul!
        builder.addI64(rAcc, rAcc, rInv)
        builder.addI64(rI, rI, rOne)
        builder.jump(bHead)

        builder.switchToBlock(bExit)
        builder.ret(rAcc)

        val opt = DynamoLicmPass().run(builder.build())
        verifier.verify(opt)

        // Entry block (reused as preheader) should now contain the hoisted MUL_I64; loop body should NOT.
        assertTrue(opt.blocks[0].instructions.any { it.opcode == DynamoOpcode.MUL_I64 })
        assertFalse(opt.blocks[2].instructions.any { it.opcode == DynamoOpcode.MUL_I64 })
    }

    @Test
    fun escapeAnalysisScalarizesNonEscapingCellsAndLocalObjects() {
        val builder = DynamoIrBuilder(
            id = "escape_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val rCell = builder.allocReg(DynamoType.Dynamic)
        val rLoaded = builder.allocReg(DynamoType.I64)
        val rObj = builder.allocReg(DynamoType.Dynamic)
        val rFieldVal = builder.allocReg(DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.I64)

        builder.loadParam(rX, 0)
        builder.allocCell(rCell, rX)
        builder.storeCell(rCell, rX)
        builder.loadCell(rLoaded, rCell)
        builder.newObject(rObj)
        builder.setField(rObj, "v", rLoaded)
        builder.getField(rFieldVal, rObj, "v")
        builder.addI64(rSum, rLoaded, rFieldVal)
        builder.ret(rSum)

        val opt = DynamoEscapeAnalysisPass().run(builder.build())
        verifier.verify(opt)

        val instrs = opt.blocks[0].instructions
        assertFalse(instrs.any { it.opcode == DynamoOpcode.ALLOC_CELL })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.LOAD_CELL })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.STORE_CELL })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.NEW_OBJECT })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.GET_FIELD })
        assertFalse(instrs.any { it.opcode == DynamoOpcode.SET_FIELD })
    }

    @Test
    fun tailCallOptimizerRewritesSelfTailRecursionToLoopJump() {
        val builder = DynamoIrBuilder(
            id = "sum_tail",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("acc", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rN = builder.allocReg(DynamoType.I64)
        val rAcc = builder.allocReg(DynamoType.I64)
        val rZero = builder.allocReg(DynamoType.I64)
        val rOne = builder.allocReg(DynamoType.I64)
        val rCmp = builder.allocReg(DynamoType.Bool)
        val rNextN = builder.allocReg(DynamoType.I64)
        val rNextAcc = builder.allocReg(DynamoType.I64)
        val rRec = builder.allocReg(DynamoType.I64)

        val b0 = builder.createBlock("entry")
        val bBase = builder.createBlock("base")
        val bStep = builder.createBlock("step")

        builder.switchToBlock(b0)
        builder.loadParam(rN, 0)
        builder.loadParam(rAcc, 1)
        builder.constI64(rZero, 0L)
        builder.cmpI64(rCmp, rN, rZero, DynamoCmpPredicate.LE)
        builder.branchIfTrue(rCmp, bBase, bStep)

        builder.switchToBlock(bBase)
        builder.ret(rAcc)

        builder.switchToBlock(bStep)
        builder.constI64(rOne, 1L)
        builder.subI64(rNextN, rN, rOne)
        builder.addI64(rNextAcc, rAcc, rN)
        builder.callDirect(rRec, "sum_tail", intArrayOf(rNextN, rNextAcc))
        builder.ret(rRec)

        val opt = DynamoTailCallOptimizerPass().run(builder.build())
        verifier.verify(opt)

        val allInstrs = opt.blocks.flatMap { it.instructions }
        assertFalse(allInstrs.any { it.opcode == DynamoOpcode.CALL_DIRECT })
        assertTrue(opt.blocks.last().instructions.last().opcode == DynamoOpcode.JUMP)
        assertEquals(1, opt.blocks.last().instructions.last().targetBlock)
    }

    @Test
    fun moduleDcePrunesDeadInternalFunctionsAndCompactsRegistersAndPools() {
        val deadHelper = DynamoIrBuilder(id = "dead_internal", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 777L)
            ret(r)
        }.build().copy(isExported = false, visibility = DynamoVisibility.PRIVATE)

        val mainFn = DynamoIrBuilder(id = "main_entry", returnType = DynamoType.I64).apply {
            val rUnused0 = allocReg(DynamoType.I64)
            val rUnused1 = allocReg(DynamoType.Dynamic)
            val rUsed = allocReg(DynamoType.I64)
            val rBoxDead = allocReg(DynamoType.Dynamic)
            constI64(rUnused0, 999L)
            constStr(rUnused1, "unused_pool_str")
            constI64(rUsed, 42L)
            box(rBoxDead, rUsed, DynamoType.I64)
            ret(rUsed)
        }.build().copy(isExported = true, visibility = DynamoVisibility.PUBLIC)

        val module = DynamoModule(
            name = "dce_mod",
            functions = listOf(deadHelper, mainFn),
            exports = listOf("main_entry")
        )

        val optMod = DynamoModuleDcePass().runModule(module, pruneInternalFunctions = true)
        verifier.verifyModule(optMod)

        assertEquals(1, optMod.functions.size)
        assertEquals("main_entry", optMod.functions[0].id)
        val optMain = optMod.functions[0]
        assertEquals(1, optMain.registerCount, "Unused registers should be compacted down to 1")
        assertEquals(1, optMain.constantPool.ints.size, "Unused int constant should be compacted")
        assertEquals(0, optMain.constantPool.strings.size, "Unused string constant should be compacted")
        assertFalse(optMain.blocks[0].instructions.any { it.opcode == DynamoOpcode.BOX })
    }

    @Test
    fun fullPipelineRunsAcrossO0O1O2O3LevelsAndProducesStats() {
        val builder = DynamoIrBuilder(
            id = "pipeline_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val r8 = builder.allocReg(DynamoType.I64)
        val rMul = builder.allocReg(DynamoType.I64)
        val rErr = builder.allocReg(DynamoType.Dynamic)

        val b0 = builder.createBlock("b0")
        val b1 = builder.createBlock("b1")
        val bCatch = builder.createBlock("catch")

        builder.switchToBlock(b0)
        builder.loadParam(rX, 0)
        builder.constI64(r8, 8L)
        builder.jump(b1)

        builder.switchToBlock(b1)
        builder.mulI64(rMul, rX, r8)
        builder.ret(rMul)

        builder.switchToBlock(bCatch)
        builder.catchException(rErr)
        builder.ret(rX)

        // Empty try region (no throwing ops inside b0..b1) -> pruned by CFG simplifier!
        builder.addTryRegion(b0, b1, bCatch, catchReg = rErr)

        val module = DynamoModule(name = "pipe_mod", functions = listOf(builder.build().copy(isExported = true)))

        val o0 = DynamoOptimizationPipeline(DynamoOptimizationLevel.O0).optimizeModule(module)
        assertEquals(module, o0)

        val pipeO2 = DynamoOptimizationPipeline(DynamoOptimizationLevel.O2)
        val o2 = pipeO2.optimizeModule(module)
        verifier.verifyModule(o2)
        assertTrue(o2.functions[0].tryRegions.isEmpty(), "Non-throwing try region should be pruned")
        assertEquals(1, o2.functions[0].blocks.size, "Linear jump chain b0 -> b1 should merge")
        assertTrue(o2.functions[0].blocks[0].instructions.any { it.opcode == DynamoOpcode.SHL_I64 })
        assertTrue(pipeO2.lastStats.roundsExecuted >= 1)

        val optimizer = DynamoIrOptimizer()
        val o3 = optimizer.optimizeModule(module, DynamoOptimizationLevel.O3)
        verifier.verifyModule(o3)
    }

    @Test
    fun pipelineDefaultsToO3AndDispatchesPluggableCustomPassesWithPrecompiledArtifacts() {
        val defaultPipeline = DynamoOptimizationPipeline()
        assertEquals(DynamoOptimizationLevel.O3, defaultPipeline.level)

        val getSpecFn = DynamoIrBuilder(id = "get_spec", returnType = DynamoType.Str).apply {
            val rStr = allocReg(DynamoType.Str)
            constStr(rStr, "k=1;m=2")
            ret(rStr)
        }.build().copy(isExported = false, visibility = DynamoVisibility.INTERNAL)

        val driverBuilder = DynamoIrBuilder(
            id = "run_loop",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        )
        val rN = driverBuilder.allocReg(DynamoType.I64)
        val rI = driverBuilder.allocReg(DynamoType.I64)
        val rOne = driverBuilder.allocReg(DynamoType.I64)
        val rCmp = driverBuilder.allocReg(DynamoType.Bool)
        val rSpec = driverBuilder.allocReg(DynamoType.Str)
        val rObj1 = driverBuilder.allocReg(DynamoType.Dynamic)
        val rObj2 = driverBuilder.allocReg(DynamoType.Dynamic)
        val rSink = driverBuilder.allocReg(DynamoType.Dynamic)

        val bEntry = driverBuilder.createBlock("entry")
        val bHead = driverBuilder.createBlock("head")
        val bBody = driverBuilder.createBlock("body")
        val bExit = driverBuilder.createBlock("exit")

        driverBuilder.switchToBlock(bEntry)
        driverBuilder.loadParam(rN, 0)
        driverBuilder.constI64(rI, 0L)
        driverBuilder.constI64(rOne, 1L)
        driverBuilder.constNull(rSink)
        driverBuilder.jump(bHead)

        driverBuilder.switchToBlock(bHead)
        driverBuilder.cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
        driverBuilder.branchIfTrue(rCmp, bBody, bExit)

        driverBuilder.switchToBlock(bBody)
        driverBuilder.callDirect(rSpec, "get_spec", intArrayOf())
        driverBuilder.callDirect(rObj1, "compile_spec", intArrayOf(rSpec))
        driverBuilder.callDirect(rObj2, "compile_spec", intArrayOf(rSpec))
        driverBuilder.callDirect(rSink, "consume_objs", intArrayOf(rObj1, rObj2))
        driverBuilder.addI64(rI, rI, rOne)
        driverBuilder.jump(bHead)

        driverBuilder.switchToBlock(bExit)
        driverBuilder.ret(rSink)

        val phaseOrderLog = ArrayList<String>()
        val precompileSpecPass = object : DynamoIrOptimizationPass {
            override val id: String = "test.precompile_spec"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_INLINE
            override val priority: Int = 20

            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                phaseOrderLog.add(id)
                var currentModule = module
                val rewrittenFns = currentModule.functions.map { fn ->
                    var updatedFn = fn
                    var fnChanged = false
                    val newBlocks = fn.blocks.map { block ->
                        val newInstrs = ArrayList<DynamoInstruction>(block.instructions.size)
                        for (instr in block.instructions) {
                            val sym = updatedFn.constantPool.symbols.getOrNull(instr.symbolIndex)
                            if (instr.opcode == DynamoOpcode.CALL_DIRECT &&
                                sym == "compile_spec" &&
                                instr.argRegs.size == 1 &&
                                instr.dst >= 0
                            ) {
                                val specStr = context.constantOf(fn.id, instr.argRegs[0]) as? String
                                if (specStr != null) {
                                    val descriptor = DynamoPrecompiledArtifactDescriptor(
                                        kindTag = "compiled-spec",
                                        key = specStr,
                                        payload = mapOf("spec" to specStr)
                                    )
                                    val (modWithPool, _) = context.internPrecompiledArtifact(currentModule, descriptor)
                                    currentModule = modWithPool
                                    val (fnWithArtifact, loadInstr) = context.buildLoadPrecompiledObject(
                                        updatedFn,
                                        instr.dst,
                                        descriptor,
                                        instr.line
                                    )
                                    updatedFn = fnWithArtifact
                                    newInstrs.add(loadInstr)
                                    fnChanged = true
                                    continue
                                }
                            }
                            newInstrs.add(instr)
                        }
                        block.copy(instructions = newInstrs)
                    }
                    if (fnChanged) updatedFn.copy(blocks = newBlocks) else fn
                }
                return currentModule.copy(functions = rewrittenFns)
            }
        }

        val postIpsccpFirst = object : DynamoIrOptimizationPass {
            override val id: String = "test.ipsccp_a"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
            override val priority: Int = 10
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                phaseOrderLog.add(id)
                return module
            }
        }
        val postIpsccpSecond = object : DynamoIrOptimizationPass {
            override val id: String = "test.ipsccp_b"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
            override val priority: Int = 50
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                phaseOrderLog.add(id)
                return module
            }
        }

        val module = DynamoModule(
            name = "ext_pass_mod",
            functions = listOf(getSpecFn, driverBuilder.build().copy(isExported = true)),
            exports = listOf("run_loop")
        )

        val optimized = DynamoIrOptimizer().optimizeModule(
            module,
            customPasses = listOf(postIpsccpSecond, precompileSpecPass, postIpsccpFirst)
        )
        verifier.verifyModule(optimized)

        // Priority ordering at POST_IPSCCP: test.ipsccp_a (10) before test.ipsccp_b (50).
        val firstIdxA = phaseOrderLog.indexOf("test.ipsccp_a")
        val firstIdxB = phaseOrderLog.indexOf("test.ipsccp_b")
        assertTrue(firstIdxA in 0 until firstIdxB, "Lower priority number must execute first")

        // get_spec was inlined and pruned by DCE.
        assertEquals(1, optimized.functions.size)
        val runLoopOpt = optimized.functions[0]
        assertEquals(1, optimized.precompiledArtifactPool.size)
        assertEquals("k=1;m=2", optimized.precompiledArtifactPool[0].key)

        // Both compile_spec calls collapsed to 1 LOAD_PRECOMPILED_OBJECT (via GVN) hoisted to entry block (via LICM).
        val allLoads = runLoopOpt.blocks.flatMap { it.instructions }.filter {
            it.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT
        }
        assertEquals(1, allLoads.size)
        assertTrue(runLoopOpt.blocks[0].instructions.any { it.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT })
        assertFalse(runLoopOpt.blocks.flatMap { it.instructions }.any {
            it.opcode == DynamoOpcode.CALL_DIRECT &&
                runLoopOpt.constantPool.symbols.getOrNull(it.symbolIndex) == "compile_spec"
        })
        // Dead CONST_STR("k=1;m=2") was eliminated and compacted out of the string constant pool.
        assertEquals(0, runLoopOpt.constantPool.strings.size)
    }

    @Test
    fun cfgSimplifierPreservesTryFinallyJumpAndGvnSeparatesNarrowRegisterTypes() {
        val tryFinallyFn = DynamoIrBuilder("cfg_try_finally", returnType = DynamoType.I64).apply {
            val rRes = allocReg(DynamoType.I64)
            val rCleanup = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bTry = createBlock("try_blk")
            val bFinally = createBlock("finally_blk")
            val bAfter = createBlock("after_blk")

            switchToBlock(bEntry)
            constI64(rRes, 7L)
            jump(bTry)

            switchToBlock(bTry)
            jump(bAfter)

            switchToBlock(bFinally)
            constBool(rCleanup, true)
            jump(bAfter)

            switchToBlock(bAfter)
            ret(rRes)

            addTryRegion(tryStartBlock = bTry, tryEndBlock = bTry, catchBlock = bFinally, finallyBlock = bFinally)
        }.build()
        val cfgOpt = DynamoCfgSimplifierPass().run(tryFinallyFn)
        verifier.verify(cfgOpt)
        assertEquals(1, cfgOpt.tryRegions.size)
        assertTrue(cfgOpt.tryRegions[0].finallyBlock >= 0)
        // entry must still enter try_blk rather than threading straight past try/finally to after_blk
        val entryJump = cfgOpt.blocks[0].instructions.last()
        assertEquals(DynamoOpcode.JUMP, entryJump.opcode)
        assertEquals(cfgOpt.tryRegions[0].tryStartBlock, entryJump.targetBlock)

        val narrowFn = DynamoIrBuilder(
            "gvn_narrow",
            params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("y", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rY = allocReg(DynamoType.I64)
            val rI8 = allocReg(DynamoType.I8)
            val rI16 = allocReg(DynamoType.I16)
            val rArr = allocReg(DynamoType.ArrayOf(DynamoType.Dynamic))
            loadParam(rX, 0)
            loadParam(rY, 1)
            addI64(rI8, rX, rY)
            addI64(rI16, rX, rY)
            newArray(rArr, intArrayOf(rI8, rI16))
            ret(rArr)
        }.build()
        val gvnOpt = DynamoGvnCsePass().run(narrowFn)
        verifier.verify(gvnOpt)
        val gvnAddOps = gvnOpt.blocks[0].instructions.count { it.opcode == DynamoOpcode.ADD_I64 }
        assertEquals(2, gvnAddOps, "Distinct narrow destination types (I8 vs I16) must not be CSE'd across truncation widths")
    }
}
