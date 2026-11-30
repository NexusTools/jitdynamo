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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DynamoOptimizerCoverageTest {
    private val verifier = DynamoIrVerifier()

    @Test
    fun pureIntrinsicRegistryCoversAllBuiltinsAndRegistryOperations() {
        val emptyReg = DynamoPureIntrinsicRegistry(includeBuiltins = false)
        assertFalse(emptyReg.isPure("math.abs"))
        assertFalse(emptyReg.hasEvaluator("math.abs"))
        assertEquals(DynamoConstantEvalResult.Leave, emptyReg.evaluate("math.abs", listOf(-5L)))

        val custom = emptyReg
            .register("impure.op", isPure = false) { _, _ -> DynamoConstantEvalResult.Value(1) }
            .withIntrinsic("pure.id", isPure = true) { _, args -> DynamoConstantEvalResult.Value(args.firstOrNull()) }
        assertTrue(custom.hasEvaluator("impure.op"))
        assertFalse(custom.isPure("impure.op"))
        assertEquals(DynamoConstantEvalResult.Leave, custom.evaluate("impure.op", emptyList()))
        assertTrue(custom.isPure("pure.id"))
        assertEquals(DynamoConstantEvalResult.Value(42), custom.evaluate("pure.id", listOf(42)))

        val reg = DynamoPureIntrinsicRegistry.DEFAULT
        assertEquals(DynamoConstantEvalResult.Value(7), reg.evaluate("math.abs", listOf(-7)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.abs", listOf(Int.MIN_VALUE)))
        assertEquals(DynamoConstantEvalResult.Value(9L), reg.evaluate("math.abs", listOf(-9L)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.abs", listOf(Long.MIN_VALUE)))
        assertEquals(DynamoConstantEvalResult.Value(2.5), reg.evaluate("math.abs", listOf(-2.5)))
        assertEquals(DynamoConstantEvalResult.Value(1.5), reg.evaluate("math.abs", listOf(-1.5f)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.abs", listOf("bad")))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.abs", emptyList()))

        assertEquals(DynamoConstantEvalResult.Value(2L), reg.evaluate("math.min", listOf(2L, 5L)))
        assertEquals(DynamoConstantEvalResult.Value(2), reg.evaluate("math.min", listOf(2, 5)))
        assertEquals(DynamoConstantEvalResult.Value(2.0), reg.evaluate("math.min", listOf(2, 5.0)))
        assertEquals(DynamoConstantEvalResult.Value(2L), reg.evaluate("math.min", listOf(2.toShort(), 5.toByte())))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.min", listOf("a", "b")))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.min", listOf(1)))

        assertEquals(DynamoConstantEvalResult.Value(5L), reg.evaluate("math.max", listOf(2L, 5L)))
        assertEquals(DynamoConstantEvalResult.Value(5), reg.evaluate("math.max", listOf(2, 5)))
        assertEquals(DynamoConstantEvalResult.Value(5.0), reg.evaluate("math.max", listOf(2.0, 5)))
        assertEquals(DynamoConstantEvalResult.Value(5L), reg.evaluate("math.max", listOf(2.toShort(), 5.toByte())))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.max", listOf("a", "b")))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.max", listOf(1)))

        assertEquals(DynamoConstantEvalResult.Value(2.0), reg.evaluate("math.floor", listOf(2.9)))
        assertEquals(DynamoConstantEvalResult.Value(3.0), reg.evaluate("math.ceil", listOf(2.1f)))
        assertEquals(DynamoConstantEvalResult.Value(3.0), reg.evaluate("math.round", listOf(3L)))
        assertEquals(DynamoConstantEvalResult.Value(2.0), reg.evaluate("math.trunc", listOf(2.7)))
        assertEquals(DynamoConstantEvalResult.Value(3.0), reg.evaluate("math.sqrt", listOf(9)))
        assertEquals(DynamoConstantEvalResult.Value(0.0), reg.evaluate("math.sin", listOf(0.toShort())))
        assertEquals(DynamoConstantEvalResult.Value(1.0), reg.evaluate("math.cos", listOf(0.toByte())))
        assertEquals(DynamoConstantEvalResult.Value(0.0), reg.evaluate("math.tan", listOf(0.0)))
        assertEquals(DynamoConstantEvalResult.Value(0.0), reg.evaluate("math.log", listOf(1.0)))
        assertEquals(DynamoConstantEvalResult.Value(1.0), reg.evaluate("math.exp", listOf(0.0)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.sqrt", listOf("nan")))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.sqrt", emptyList()))
        assertEquals(DynamoConstantEvalResult.Value(8.0), reg.evaluate("math.pow", listOf(2, 3)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.pow", listOf(2)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("math.pow", listOf("x", 2)))

        assertEquals(DynamoConstantEvalResult.Value(5L), reg.evaluate("str.length", listOf("hello")))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("str.length", listOf(123)))
        assertEquals(DynamoConstantEvalResult.Value("hi"), reg.evaluate("str.trim", listOf("  hi  ")))
        assertEquals(DynamoConstantEvalResult.Value("HI"), reg.evaluate("str.toUpperCase", listOf("hi")))
        assertEquals(DynamoConstantEvalResult.Value("hi"), reg.evaluate("str.toLowerCase", listOf("HI")))
        assertEquals(DynamoConstantEvalResult.Value(true), reg.evaluate("str.contains", listOf("hello", "ell")))
        assertEquals(DynamoConstantEvalResult.Value(true), reg.evaluate("str.startsWith", listOf("hello", "he")))
        assertEquals(DynamoConstantEvalResult.Value(true), reg.evaluate("str.endsWith", listOf("hello", "lo")))
        assertEquals(DynamoConstantEvalResult.Value(1L), reg.evaluate("str.indexOf", listOf("hello", "ell")))
        assertEquals(DynamoConstantEvalResult.Value("ell"), reg.evaluate("str.substring", listOf("hello", 1, 4)))
        assertEquals(DynamoConstantEvalResult.Value("ello"), reg.evaluate("str.substring", listOf("hello", 1)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("str.substring", listOf("hello", -1, 2)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("str.substring", listOf("hello", 4, 2)))
        assertEquals(DynamoConstantEvalResult.Value("a12.5truenull"), reg.evaluate("str.concat", listOf("a", 1, 2.5, true, null)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("str.concat", listOf(Any())))
        assertEquals(DynamoConstantEvalResult.Value(101L), reg.evaluate("str.charCodeAt", listOf("hello", 1)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("str.charCodeAt", listOf("hello", 99)))

        val encoded = (reg.evaluate("utf8.encode", listOf("abc")) as DynamoConstantEvalResult.Value).value as ByteArray
        assertEquals("abc", (reg.evaluate("utf8.decode", listOf(encoded)) as DynamoConstantEvalResult.Value).value)
        assertEquals(DynamoConstantEvalResult.Value(3L), reg.evaluate("bytes.length", listOf(encoded)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("utf8.encode", listOf(1)))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("utf8.decode", listOf("notbytes")))
        assertEquals(DynamoConstantEvalResult.Leave, reg.evaluate("bytes.length", listOf("notbytes")))
    }

    @Test
    fun constantPrecomputerCoversAllCtfeOpcodesAndByteSinks() {
        val subPure = DynamoIrBuilder("sub_pure", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rx = allocReg(DynamoType.I64)
            val r2 = allocReg(DynamoType.I64)
            val ro = allocReg(DynamoType.I64)
            loadParam(rx, 0)
            constI64(r2, 2L)
            addI64(ro, rx, r2)
            ret(ro)
        }.build()

        val voidPure = DynamoIrBuilder("void_pure", returnType = DynamoType.Void).apply {
            nop()
            retVoid()
        }.build()

        // Exercises nearly every CTFE opcode inside one deterministic pure function
        val bigPure = DynamoIrBuilder(
            "big_ctfe",
            params = listOf(DynamoParamDecl("seed", DynamoType.I64), DynamoParamDecl("bytes", DynamoType.Ref("ByteArray"))),
            returnType = DynamoType.Str
        ).apply {
            val rSeed = allocReg(DynamoType.I64)
            val rBytes = allocReg(DynamoType.Ref("ByteArray"))
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rF1 = allocReg(DynamoType.F64)
            val rF2 = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rNull = allocReg(DynamoType.Dynamic)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rTmp = allocReg(DynamoType.I64)
            val rFTmp = allocReg(DynamoType.F64)
            val rStrOut = allocReg(DynamoType.Str)

            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bSw1 = createBlock("sw1")
            val bSwDef = createBlock("swdef")

            switchToBlock(b0)
            nop()
            loadParam(rSeed, 0)
            loadParam(rBytes, 1)
            val rDivConst = allocReg(DynamoType.I64)
            constI32(rI32, 7)
            convI32ToI64(rI64, rI32)
            addI64(rI64, rI64, rSeed)
            subI64(rI64, rI64, rSeed)
            constI64(rDivConst, 7L)
            mulI64(rTmp, rI64, rI64)
            divI64(rTmp, rTmp, rDivConst)
            remI64(rTmp, rTmp, rDivConst)
            negI64(rTmp, rTmp)
            andI64(rTmp, rTmp, rI64)
            orI64(rTmp, rTmp, rI64)
            xorI64(rTmp, rTmp, rI64)
            shlI64(rTmp, rI64, rSeed)
            shrI64(rTmp, rTmp, rSeed)
            ushrI64(rTmp, rTmp, rSeed)
            cmpI64(rBool, rTmp, rI64, DynamoCmpPredicate.EQ)
            convI64ToF64(rF1, rI64)
            constF64(rF2, 2.5)
            addF64(rFTmp, rF1, rF2)
            subF64(rFTmp, rFTmp, rF2)
            mulF64(rFTmp, rFTmp, rF2)
            divF64(rFTmp, rFTmp, rF2)
            remF64(rFTmp, rFTmp, rF2)
            negF64(rFTmp, rFTmp)
            cmpF64(rBool, rFTmp, rF2, DynamoCmpPredicate.LT)
            convF64ToI64(rTmp, rF2)
            convI64ToI32(rI32, rTmp)
            box(rDyn, rI32, DynamoType.I32)
            convI32ToI64(rI64, rI32)
            callDirect(rTmp, "sub_pure", intArrayOf(rI64))
            callDirect(rNull, "void_pure", intArrayOf())
            callDirect(rTmp, "math.abs", intArrayOf(rTmp))
            constNull(rNull)
            constBool(rBool, false)
            branchIfFalse(rBool, b1, b2)

            switchToBlock(b1)
            jump(b2)

            switchToBlock(b2)
            switchTable(rTmp, longArrayOf(4L, 99L), intArrayOf(bSw1, bSwDef), bSwDef)

            switchToBlock(bSw1)
            constStr(rStr, "v=")
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rStrOut, argRegs = intArrayOf(rStr, rTmp, rNull)))
            ret(rStrOut)

            switchToBlock(bSwDef)
            constStr(rStrOut, "def")
            ret(rStrOut)
        }.build()

        // Also test CTFE abort paths: div-by-zero, infinite/exceeded steps, and byte-sink promotion via UNBOX/DYN_CAST/param
        val divZeroPure = DynamoIrBuilder("div_zero_pure", params = listOf(DynamoParamDecl("d", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rD = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.I64)
            loadParam(rD, 0)
            constI64(r1, 10L)
            divI64(rRes, r1, rD)
            ret(rRes)
        }.build()

        val unboxConcatPure = DynamoIrBuilder("unbox_concat_pure", params = listOf(DynamoParamDecl("n", DynamoType.I32)), returnType = DynamoType.Str).apply {
            val rN = allocReg(DynamoType.I32)
            val rBox = allocReg(DynamoType.Dynamic)
            val rUnbox = allocReg(DynamoType.I64)
            val rPrefix = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            loadParam(rN, 0)
            box(rBox, rN, DynamoType.I32)
            unbox(rUnbox, rBox, DynamoType.I64)
            constStr(rPrefix, "u=")
            dynBinary(DynamoOpcode.DYN_CONCAT, rOut, rPrefix, rUnbox)
            ret(rOut)
        }.build().copy(effects = DynamoFunctionEffects(isPure = true, isNoThrow = true))

        val byteSinkConsumer = DynamoIrBuilder(
            "byte_sink_fn",
            params = listOf(DynamoParamDecl("buf", DynamoType.Ref("kotlin.ByteArray"))),
            returnType = DynamoType.I64
        ).apply {
            val rBuf = allocReg(DynamoType.Ref("kotlin.ByteArray"))
            val rLen = allocReg(DynamoType.I64)
            loadParam(rBuf, 0)
            callDirect(rLen, "bytes.length", intArrayOf(rBuf))
            ret(rLen)
        }.build()

        val driver = DynamoIrBuilder(
            "driver",
            params = listOf(DynamoParamDecl("dyn", DynamoType.Str)),
            returnType = DynamoType.Str
        ).apply {
            val rDyn = allocReg(DynamoType.Str)
            val r1 = allocReg(DynamoType.I64)
            val r0 = allocReg(DynamoType.I64)
            val rStrBytes = allocReg(DynamoType.Str)
            val rBytes = allocReg(DynamoType.Ref("ByteArray"))
            val rBig = allocReg(DynamoType.Str)
            val rUnboxConcat = allocReg(DynamoType.Str)
            val rDz = allocReg(DynamoType.I64)
            val rSink1 = allocReg(DynamoType.Str)
            val rSink2 = allocReg(DynamoType.Str)
            val rCastBytes = allocReg(DynamoType.Ref("bytes"))
            val rLen = allocReg(DynamoType.I64)
            val rA = allocReg(DynamoType.Str)
            val rB = allocReg(DynamoType.Str)
            val rC1 = allocReg(DynamoType.Str)
            val rC2 = allocReg(DynamoType.Str)

            loadParam(rDyn, 0)
            constI64(r1, 1L)
            constI64(r0, 0L)
            constStr(rStrBytes, "abc")
            callDirect(rBytes, "utf8.encode", intArrayOf(rStrBytes))
            callDirect(rBig, "big_ctfe", intArrayOf(r1, rBytes))
            callDirect(rUnboxConcat, "unbox_concat_pure", intArrayOf(r1))
            callDirect(rDz, "div_zero_pure", intArrayOf(r0)) // leaves call untouched because div by 0
            constStr(rSink1, "payload1")
            callDirect(rLen, "byte_sink_fn", intArrayOf(rSink1))
            constStr(rSink2, "payload2")
            dynCast(rCastBytes, rSink2, DynamoType.Ref("bytes"))
            constStr(rA, "A")
            constStr(rB, "B")
            dynBinary(DynamoOpcode.DYN_CONCAT, rC1, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_CONCAT, rC2, rC1, rB) // reassociates to dyn + "AB"
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rC2, argRegs = intArrayOf(rC2)))
            ret(rC2)
        }.build().copy(isExported = true)

        val mod = DynamoModule("ctfe_full", functions = listOf(subPure, voidPure, bigPure, divZeroPure, byteSinkConsumer, driver), exports = listOf("driver"))
        val effectsMod = DynamoEffectAnalyzer().analyzeModule(mod)
        val withExtraPure = effectsMod.copy(functions = effectsMod.functions + unboxConcatPure)
        val precomp = DynamoConstantPrecomputerPass(maxCtfeSteps = 1000, maxCtfeDepth = 8).runModule(withExtraPure)
        verifier.verifyModule(precomp)

        val optDriver = precomp.functions.first { it.id == "driver" }
        assertTrue(optDriver.constantPool.strings.contains("v=4null"))
        assertTrue(optDriver.constantPool.strings.contains("u=1"))
        assertTrue(optDriver.constantPool.strings.contains("AB"))
        assertTrue(optDriver.blocks[0].instructions.any { it.opcode == DynamoOpcode.CONST_BYTES })
        assertTrue(optDriver.blocks[0].instructions.any {
            it.opcode == DynamoOpcode.CALL_DIRECT && optDriver.constantPool.symbols.getOrNull(it.symbolIndex) == "div_zero_pure"
        })

        // Also test maxCtfeSteps = 1 abort path
        val tinySteps = DynamoConstantPrecomputerPass(maxCtfeSteps = 1).runModule(effectsMod)
        verifier.verifyModule(tinySteps)
    }

    @Test
    fun ipsccpCoversDiamondMeetSwitchGuardsAndTypeNormalizations() {
        val helper = DynamoIrBuilder(
            "ipsccp_helper",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.Void
        ).apply {
            val rX = allocReg(DynamoType.I32)
            loadParam(rX, 0)
            retVoid()
        }.build().copy(isExported = false, visibility = DynamoVisibility.INTERNAL)

        val main = DynamoIrBuilder(
            "ipsccp_main",
            params = listOf(DynamoParamDecl("unk", DynamoType.Bool)),
            returnType = DynamoType.I64
        ).apply {
            val rUnk = allocReg(DynamoType.Bool)
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rC = allocReg(DynamoType.I32)
            val rF = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rNull = allocReg(DynamoType.Dynamic)
            val rObj = allocReg(DynamoType.Ref("Widget"))
            val rVoid = allocReg(DynamoType.Dynamic)
            val rSw = allocReg(DynamoType.I32)
            val rAbs = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)

            val bEntry = createBlock("entry")
            val bLeft = createBlock("left")
            val bRight = createBlock("right")
            val bJoin = createBlock("join")
            val bSw1 = createBlock("sw1")
            val bSwDef = createBlock("swdef")
            val bGuardPass = createBlock("gpass")
            val bGuardFail = createBlock("gfail")
            val bCatch = createBlock("catch")

            switchToBlock(bEntry)
            loadParam(rUnk, 0)
            constI32(rC, -5)
            callDirect(rAbs, "math.abs", intArrayOf(rC))
            callDirect(rVoid, "ipsccp_helper", intArrayOf(rC))
            constF64(rF, 4.0)
            negF64(rF, rF)
            convF64ToI64(rA, rF)
            convI64ToF64(rF, rA)
            cmpF64(rBool, rF, rF, DynamoCmpPredicate.EQ)
            constStr(rStr, "x")
            dynBinary(DynamoOpcode.DYN_CONCAT, rStr, rStr, rC)
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rStr, argRegs = intArrayOf(rStr, rBool)))
            constNull(rNull)
            newObject(rObj, "Widget")
            branchIfFalse(rUnk, bLeft, bRight)

            switchToBlock(bLeft)
            constI64(rB, 10L)
            constI32(rSw, 1)
            jump(bJoin)

            switchToBlock(bRight)
            constI64(rB, 10L)
            constI32(rSw, 1)
            jump(bJoin)

            switchToBlock(bJoin)
            // Both rB == 10L and rSw == 1 agree across diamond!
            switchTable(rSw, longArrayOf(1L, 2L), intArrayOf(bSw1, bSwDef), bSwDef)

            switchToBlock(bSw1)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rObj, srcA = rObj, typeArg = DynamoType.Ref("Widget"), targetBlock = bGuardPass, falseBlock = bGuardFail))

            switchToBlock(bSwDef)
            ret(rB)

            switchToBlock(bGuardPass)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rB, srcA = rB, typeArg = DynamoType.I64, targetBlock = bGuardFail, falseBlock = bGuardFail))

            switchToBlock(bGuardFail)
            addI64(rB, rB, rAbs)
            ret(rB)

            switchToBlock(bCatch)
            catchException(rErr)
            ret(rB)

            addTryRegion(bSw1, bGuardFail, bCatch, catchReg = rErr)
        }.build().copy(isExported = true)

        val mod = DynamoModule("ipsccp_full", functions = listOf(helper, main), exports = listOf("ipsccp_main"))
        val analyzed = DynamoEffectAnalyzer().analyzeModule(mod)
        val ipsccp = DynamoIpsccpPass()
        val (rewritten, knownConsts) = ipsccp.runModuleWithFacts(analyzed)
        verifier.verifyModule(rewritten)
        assertTrue(knownConsts.isNotEmpty())
        val mainOpt = rewritten.functions.first { it.id == "ipsccp_main" }
        assertTrue(mainOpt.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.CONST_I64 && it.immLong == 15L } })
    }

    @Test
    fun typeSpecializerCoversAllDynOpsAndBoxUnboxCancellations() {
        val baseClass = DynamoClassDecl(
            name = "Base",
            fields = listOf(DynamoFieldDecl("baseVal", DynamoType.F64))
        )
        val subClass = DynamoClassDecl(
            name = "Sub",
            superClass = "Base",
            fields = listOf(DynamoFieldDecl("intVal", DynamoType.I32))
        )

        val calleeFn = DynamoIrBuilder("typed_callee", returnType = DynamoType.F64).apply {
            val rf = allocReg(DynamoType.F64)
            constF64(rf, 1.5)
            ret(rf)
        }.build()

        val builder = DynamoIrBuilder(
            "Sub.compute",
            params = listOf(
                DynamoParamDecl("i32", DynamoType.I32),
                DynamoParamDecl("i64", DynamoType.I64),
                DynamoParamDecl("f64", DynamoType.F64),
                DynamoParamDecl("flag", DynamoType.Bool)
            ),
            returnType = DynamoType.Bool
        )
        val rI32 = builder.allocReg(DynamoType.I32)
        val rI64 = builder.allocReg(DynamoType.I64)
        val rF64 = builder.allocReg(DynamoType.F64)
        val rFlag = builder.allocReg(DynamoType.Bool)
        val rSelf = builder.allocReg(DynamoType.Ref("Sub"))
        val rBaseVal = builder.allocReg(DynamoType.Dynamic)
        val rIntVal = builder.allocReg(DynamoType.Dynamic)
        val rCallF = builder.allocReg(DynamoType.Dynamic)
        val rDynI = builder.allocReg(DynamoType.Dynamic)
        val rDynF = builder.allocReg(DynamoType.Dynamic)
        val rMultiDef = builder.allocReg(DynamoType.Dynamic)
        val rCmp = builder.allocReg(DynamoType.Dynamic)
        val rBoxI = builder.allocReg(DynamoType.Dynamic)
        val rUnboxDirect = builder.allocReg(DynamoType.I64)

        val b0 = builder.createBlock("b0")
        val bNext = builder.createBlock("b1")
        builder.switchToBlock(b0)
        builder.loadParam(rI32, 0)
        builder.loadParam(rI64, 1)
        builder.loadParam(rF64, 2)
        builder.loadParam(rFlag, 3)
        builder.loadThis(rSelf)
        builder.getField(rBaseVal, rSelf, "baseVal")
        builder.getField(rIntVal, rSelf, "intVal")
        builder.callDirect(rCallF, "typed_callee", intArrayOf())

        // Integer DYN_* ops
        builder.dynBinary(DynamoOpcode.DYN_SUB, rDynI, rI32, rI64)
        builder.dynBinary(DynamoOpcode.DYN_MUL, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_DIV, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_MOD, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_BIT_AND, rDynI, rI32, rI64)
        builder.dynBinary(DynamoOpcode.DYN_BIT_OR, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_BIT_XOR, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_SHL, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_SHR, rDynI, rDynI, rI64)
        builder.dynBinary(DynamoOpcode.DYN_USHR, rDynI, rDynI, rI64)
        builder.dynUnary(DynamoOpcode.DYN_NEG, rDynI, rI32)

        // Float DYN_* ops (including mixed I32/F64)
        builder.dynBinary(DynamoOpcode.DYN_ADD, rDynF, rI32, rBaseVal)
        builder.dynBinary(DynamoOpcode.DYN_SUB, rDynF, rDynF, rCallF)
        builder.dynBinary(DynamoOpcode.DYN_MUL, rDynF, rDynF, rF64)
        builder.dynBinary(DynamoOpcode.DYN_DIV, rDynF, rDynF, rF64)
        builder.dynBinary(DynamoOpcode.DYN_MOD, rDynF, rDynF, rF64)
        builder.dynUnary(DynamoOpcode.DYN_NEG, rDynF, rF64)

        // Multi-def Dynamic register reused across incompatible types
        builder.dynBinary(DynamoOpcode.DYN_ADD, rMultiDef, rI64, rI64)
        builder.constStr(rMultiDef, "str_reuse")

        // All comparison + NOT specializations
        builder.dynBinary(DynamoOpcode.DYN_EQ, rCmp, rFlag, rFlag)
        builder.dynBinary(DynamoOpcode.DYN_NE, rCmp, rI32, rI64)
        builder.dynBinary(DynamoOpcode.DYN_STRICT_EQ, rCmp, rI64, rI64)
        builder.dynBinary(DynamoOpcode.DYN_STRICT_NE, rCmp, rF64, rI32)
        builder.dynBinary(DynamoOpcode.DYN_LT, rCmp, rI64, rI64)
        builder.dynBinary(DynamoOpcode.DYN_LE, rCmp, rF64, rF64)
        builder.dynBinary(DynamoOpcode.DYN_GT, rCmp, rI64, rI64)
        builder.dynBinary(DynamoOpcode.DYN_GE, rCmp, rF64, rF64)
        builder.dynUnary(DynamoOpcode.DYN_NOT, rCmp, rFlag)
        builder.dynUnary(DynamoOpcode.DYN_NOT, rCmp, rI32)
        builder.dynUnary(DynamoOpcode.DYN_TO_BOOL, rCmp, rFlag)
        builder.dynCast(rUnboxDirect, rI64, DynamoType.I64)
        builder.box(rBoxI, rI64, DynamoType.I64)
        builder.unbox(rUnboxDirect, rBoxI, DynamoType.I64)
        builder.dynCast(rUnboxDirect, rBoxI, DynamoType.I64)
        builder.unbox(rUnboxDirect, rI64, DynamoType.I64)
        val rBoxFlag = builder.allocReg(DynamoType.Dynamic)
        builder.box(rBoxFlag, rFlag, DynamoType.Bool)
        builder.dynUnary(DynamoOpcode.DYN_TO_BOOL, rCmp, rBoxFlag)
        builder.emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rUnboxDirect, srcA = rI64, typeArg = DynamoType.I64, targetBlock = bNext, falseBlock = bNext))

        builder.switchToBlock(bNext)
        builder.ret(rCmp)

        val mod = DynamoModule(
            name = "spec_full",
            classes = listOf(baseClass, subClass.copy(methods = listOf(DynamoMethodDecl("compute", function = builder.build())))),
            functions = listOf(calleeFn)
        )
        val pass = DynamoTypeSpecializerPass()
        val specialized = pass.runModule(mod)
        verifier.verifyModule(specialized)
        val inferred = pass.collectInferredTypes(specialized)
        assertTrue(inferred.containsKey("Sub.compute"))

        val optMethod = specialized.classes.first { it.name == "Sub" }.methods[0].function
        val opcodes = optMethod.blocks.flatMap { it.instructions }.map { it.opcode }.toSet()
        assertTrue(DynamoOpcode.SUB_I64 in opcodes)
        assertTrue(DynamoOpcode.DIV_F64 in opcodes)
        assertTrue(DynamoOpcode.CMP_F64 in opcodes)
        assertTrue(DynamoOpcode.CMP_I64 in opcodes)
        assertTrue(DynamoOpcode.NEG_F64 in opcodes)
        assertFalse(DynamoOpcode.DYN_SUB in opcodes)
        assertFalse(DynamoOpcode.DYN_NOT in opcodes)
    }

    @Test
    fun gvnCseCoversStrengthReductionAllExprKeysAndEpochInvalidation() {
        val cfgCls = DynamoClassDecl(
            name = "Cfg",
            fields = listOf(
                DynamoFieldDecl("roField", DynamoType.I64, modifiers = setOf(DynamoModifier.READONLY)),
                DynamoFieldDecl("mutField", DynamoType.I64)
            ),
            staticFields = listOf(
                DynamoFieldDecl("RO_STATIC", DynamoType.I64, modifiers = setOf(DynamoModifier.FINAL)),
                DynamoFieldDecl("MUT_STATIC", DynamoType.I64)
            )
        )
        val regexDesc = DynamoRegexDescriptor("^[a-z]+$", "i")
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d")
        val artDesc = DynamoPrecompiledArtifactDescriptor("table", "k1")

        val builder = DynamoIrBuilder(
            "gvn_full",
            params = listOf(
                DynamoParamDecl("x", DynamoType.I64),
                DynamoParamDecl("cond", DynamoType.Bool),
                DynamoParamDecl("obj", DynamoType.Ref("Cfg"))
            ),
            returnType = DynamoType.I64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val rCond = builder.allocReg(DynamoType.Bool)
        val rObj = builder.allocReg(DynamoType.Ref("Cfg"))
        val r1 = builder.allocReg(DynamoType.I64)
        val r4 = builder.allocReg(DynamoType.I64)
        val rPos = builder.allocReg(DynamoType.I64)
        val rSignedDiv = builder.allocReg(DynamoType.I64)
        val rSignedRem = builder.allocReg(DynamoType.I64)
        val rPosDiv = builder.allocReg(DynamoType.I64)
        val rPosRem = builder.allocReg(DynamoType.I64)
        val rDiv1 = builder.allocReg(DynamoType.I64)
        val rRem1 = builder.allocReg(DynamoType.I64)
        val rMul1 = builder.allocReg(DynamoType.I64)
        val rNeg1 = builder.allocReg(DynamoType.I64)
        val rNeg2 = builder.allocReg(DynamoType.I64)
        val rRoS1 = builder.allocReg(DynamoType.I64)
        val rRoS2 = builder.allocReg(DynamoType.I64)
        val rMutS1 = builder.allocReg(DynamoType.I64)
        val rMutS2 = builder.allocReg(DynamoType.I64)
        val rMutF1 = builder.allocReg(DynamoType.I64)
        val rMutF2 = builder.allocReg(DynamoType.I64)
        val rRx1 = builder.allocReg(DynamoType.Dynamic)
        val rRx2 = builder.allocReg(DynamoType.Dynamic)
        val rFmt1 = builder.allocReg(DynamoType.Dynamic)
        val rFmt2 = builder.allocReg(DynamoType.Dynamic)
        val rArt1 = builder.allocReg(DynamoType.Dynamic)
        val rArt2 = builder.allocReg(DynamoType.Dynamic)
        val rSub1 = builder.allocReg(DynamoType.I64)
        val rSub2 = builder.allocReg(DynamoType.I64)
        val rCmp1 = builder.allocReg(DynamoType.Bool)
        val rCmp2 = builder.allocReg(DynamoType.Bool)

        val b0 = builder.createBlock("b0")
        val bT = builder.createBlock("bT")
        val bF = builder.createBlock("bF")
        val bJoin = builder.createBlock("bJoin")

        builder.switchToBlock(b0)
        builder.loadParam(rX, 0)
        builder.loadParam(rCond, 1)
        builder.loadParam(rObj, 2)
        builder.constI64(r1, 1L)
        builder.constI64(r4, 4L)
        builder.mulI64(rMul1, r1, rX)
        builder.divI64(rDiv1, rX, r1)
        builder.remI64(rRem1, rX, r1)
        builder.divI64(rSignedDiv, rX, r4)
        builder.remI64(rSignedRem, rX, r4)
        builder.andI64(rPos, rX, r4) // non-negative!
        builder.divI64(rPosDiv, rPos, r4)
        builder.remI64(rPosRem, rPos, r4)

        builder.negI64(rNeg1, rX)
        builder.negI64(rNeg2, rX)
        builder.subI64(rSub1, rX, r4)
        builder.subI64(rSub2, rX, r4)
        builder.cmpI64(rCmp1, rX, r4, DynamoCmpPredicate.EQ)
        builder.cmpI64(rCmp2, r4, rX, DynamoCmpPredicate.EQ)

        builder.getStatic(rRoS1, "Cfg.RO_STATIC")
        builder.getStatic(rMutS1, "Cfg.MUT_STATIC")
        builder.setStatic("Cfg.MUT_STATIC", r1)
        builder.getStatic(rRoS2, "Cfg.RO_STATIC") // still CSE-able (readonly)
        builder.getStatic(rMutS2, "Cfg.MUT_STATIC") // NOT CSE-able (epoch bumped)

        builder.getField(rMutF1, rObj, "mutField")
        builder.setField(rObj, "mutField", r1)
        builder.getField(rMutF2, rObj, "mutField") // NOT CSE-able (field epoch bumped)
        builder.branchIfTrue(rCond, bT, bF)

        builder.switchToBlock(bT)
        builder.jump(bJoin)

        builder.switchToBlock(bF)
        builder.setField(rObj, "mutField", r4)
        builder.jump(bJoin)

        builder.switchToBlock(bJoin)
        builder.addI64(rX, rPosDiv, rPosRem)
        builder.ret(rX)

        val built = builder.build()
        val withPools = built.copy(
            blocks = built.blocks.mapIndexed { idx, blk ->
                if (idx != 0) blk else blk.copy(
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = rRx1, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = rRx2, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = rFmt1, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = rFmt2, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = rArt1, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = rArt2, constIndex = 0)
                    ) + blk.instructions
                )
            },
            constantPool = DynamoConstantPool(
                ints = built.constantPool.ints,
                doubles = built.constantPool.doubles,
                strings = built.constantPool.strings,
                symbols = built.constantPool.symbols,
                byteBlobs = built.constantPool.byteBlobs,
                regexDescriptors = arrayOf(regexDesc),
                formatTemplates = arrayOf(fmtDesc),
                precompiledArtifacts = arrayOf(artDesc)
            )
        )

        val mod = DynamoModule("gvn_mod", classes = listOf(cfgCls), functions = listOf(withPools))
        val optMod = DynamoGvnCsePass().runModule(mod)
        verifier.verifyModule(optMod)
        val optFn = optMod.functions[0]
        val b0Instrs = optFn.blocks[0].instructions
        // Strength reduction eliminated all DIV_I64 / REM_I64 / MUL_I64
        assertFalse(b0Instrs.any { it.opcode == DynamoOpcode.DIV_I64 })
        assertFalse(b0Instrs.any { it.opcode == DynamoOpcode.REM_I64 })
        assertFalse(b0Instrs.any { it.opcode == DynamoOpcode.MUL_I64 })
        // Duplicate regex/format/artifact loads CSE'd down to 1 each
        assertEquals(1, b0Instrs.count { it.opcode == DynamoOpcode.LOAD_PRECOMPILED_REGEX })
        assertEquals(1, b0Instrs.count { it.opcode == DynamoOpcode.LOAD_FORMAT_TEMPLATE })
        assertEquals(1, b0Instrs.count { it.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT })
        // Readonly GET_STATIC CSE'd to 1, mutable GET_STATIC kept as 2
        assertEquals(3, b0Instrs.count { it.opcode == DynamoOpcode.GET_STATIC })
    }

    @Test
    fun effectAnalyzerCoversAllOpcodesAndMutualRecursionScc() {
        // Mutual recursion: ping <-> pong
        val ping = DynamoIrBuilder("ping", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val r0 = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rRes = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bBase = createBlock("base")
            val bRec = createBlock("rec")
            switchToBlock(b0)
            loadParam(rN, 0)
            constI64(r0, 0L)
            cmpI64(rCmp, rN, r0, DynamoCmpPredicate.LE)
            branchIfTrue(rCmp, bBase, bRec)
            switchToBlock(bBase)
            ret(r0)
            switchToBlock(bRec)
            constI64(r1, 1L)
            subI64(rN, rN, r1)
            callDirect(rRes, "pong", intArrayOf(rN))
            ret(rRes)
        }.build()

        val pong = DynamoIrBuilder("pong", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.I64)
            loadParam(rN, 0)
            callDirect(rRes, "ping", intArrayOf(rN))
            ret(rRes)
        }.build()

        val impureOps = DynamoIrBuilder(
            "impure_ops",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rObj = allocReg(DynamoType.Dynamic)
            val rTmp = allocReg(DynamoType.Dynamic)
            val rCell = allocReg(DynamoType.Dynamic)
            val rLocalCell = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.Dynamic)
            val rClosure = allocReg(DynamoType.Dynamic)
            loadParam(rObj, 0)
            allocCell(rLocalCell, rObj)
            storeCell(rLocalCell, rObj)
            loadCell(rTmp, rLocalCell)
            allocCell(rCell, rObj)
            storeCell(rCell, rObj)
            newArray(rArr, intArrayOf(rObj))
            makeClosure(rClosure, "pong", intArrayOf(rCell))
            getField(rTmp, rObj, "a")
            setField(rObj, "a", rTmp)
            getStatic(rTmp, "G.x")
            setStatic("G.x", rTmp)
            loadEnv(rTmp, "e")
            storeEnv("e", rTmp)
            defineEnv("e2", rTmp)
            callVirtual(rTmp, rObj, "m")
            callMethodIc(rTmp, rObj, "m2")
            callDynamic(rTmp, rClosure, intArrayOf(rObj))
            newInstance(rTmp, "Foo", intArrayOf(rObj))
            construct(rTmp, rClosure, intArrayOf(rObj))
            callDirect(rTmp, "unknown_extern", intArrayOf(rObj))
            ret(rTmp)
        }.build()

        val mod = DynamoModule("eff_mod", functions = listOf(ping, pong, impureOps))
        val analyzed = DynamoEffectAnalyzer().analyzeModule(mod)
        val effPing = analyzed.functions.first { it.id == "ping" }.effects
        val effImpure = analyzed.functions.first { it.id == "impure_ops" }.effects
        assertTrue(effPing.isPure)
        assertTrue(effPing.isNoThrow)
        assertFalse(effPing.isInlineCandidate)
        assertFalse(effImpure.isPure)
        assertFalse(effImpure.isReadOnly)
        assertFalse(effImpure.isNoThrow)
        assertFalse(effImpure.isNoAlloc)
        assertTrue(effImpure.mayMutateGlobals)
        assertTrue(effImpure.mayEscapeArgs)
    }

    @Test
    fun devirtualizerEscapeLicmTcoCfgDceAndContextHelpersWorkTogether() {
        // 1. Abstract base class + unique concrete subclass
        val baseCls = DynamoClassDecl(
            name = "GreeterBase",
            modifiers = setOf(DynamoModifier.ABSTRACT),
            methods = listOf(DynamoMethodDecl("greet", function = DynamoIrBuilder("GreeterBase.greet", returnType = DynamoType.I64).apply {
                val r = allocReg(DynamoType.I64); constI64(r, 0L); ret(r)
            }.build()))
        )

        val implFn = DynamoIrBuilder("Impl.greet", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 7L); ret(r) // no LOAD_THIS!
        }.build()
        val implCls = DynamoClassDecl(
            name = "Impl",
            superClass = "GreeterBase",
            fields = listOf(DynamoFieldDecl("prop", DynamoType.I64, getterFunctionId = "Impl.getProp")),
            methods = listOf(DynamoMethodDecl("greet", function = implFn))
        )
        val devirtDriver = DynamoIrBuilder("use_iface", params = listOf(DynamoParamDecl("g", DynamoType.Ref("GreeterBase"))), returnType = DynamoType.I64).apply {
            val rG = allocReg(DynamoType.Ref("GreeterBase"))
            val rOut = allocReg(DynamoType.I64)
            loadParam(rG, 0)
            callMethodIc(rOut, rG, "greet")
            ret(rOut)
        }.build().copy(isExported = true)

        val devirtMod = DynamoDevirtualizerPass().runModule(
            DynamoModule("dv", classes = listOf(baseCls, implCls), functions = listOf(devirtDriver))
        )
        verifier.verifyModule(devirtMod)
        assertTrue(devirtMod.functions[0].blocks[0].instructions.any { it.opcode == DynamoOpcode.CALL_DIRECT })

        // 2. Escape analysis: non-escaping NEW_ARRAY + NEW_OBJECT with IC + escaping ALLOC_CELL
        val escFn = DynamoIrBuilder("esc_arr", params = listOf(DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rK = allocReg(DynamoType.I64)
            val r0 = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val rArr = allocReg(DynamoType.Dynamic)
            val rObj = allocReg(DynamoType.Dynamic)
            val rEmptyObj = allocReg(DynamoType.Dynamic)
            val rCell = allocReg(DynamoType.Dynamic)
            val rV = allocReg(DynamoType.I64)
            val rV2 = allocReg(DynamoType.I64)
            loadParam(rK, 0)
            constI64(r0, 0L)
            constI64(r1, 1L)
            newArray(rArr, intArrayOf(rK))
            setIndex(rArr, r1, rK)
            getIndex(rV, rArr, r1)
            newObject(rEmptyObj)
            newObject(rObj)
            setPropIc(rObj, "p", rV)
            getPropIc(rV2, rObj, "p")
            allocCell(rCell, rV2)
            addI64(rV, rV, rV2)
            ret(rV)
        }.build()
        val escOpt = DynamoEscapeAnalysisPass().run(escFn)
        verifier.verify(escOpt)
        assertFalse(escOpt.blocks[0].instructions.any { it.opcode == DynamoOpcode.NEW_ARRAY || it.opcode == DynamoOpcode.NEW_OBJECT })

        // 3. TCO swapped arguments: gcd(a, b) -> gcd(b, a % b)
        val gcdFn = DynamoIrBuilder("gcd", params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val r0 = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rRem = allocReg(DynamoType.I64)
            val rRec = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bDone = createBlock("done")
            val bRec = createBlock("rec")
            switchToBlock(b0)
            loadParam(rA, 0)
            loadParam(rB, 1)
            constI64(r0, 0L)
            cmpI64(rCmp, rB, r0, DynamoCmpPredicate.EQ)
            branchIfTrue(rCmp, bDone, bRec)
            switchToBlock(bDone)
            ret(rA)
            switchToBlock(bRec)
            remI64(rRem, rA, rB)
            callDirect(rRec, "gcd", intArrayOf(rB, rRem))
            ret(rRec)
        }.build()
        val tcoGcd = DynamoTailCallOptimizerPass().run(gcdFn)
        verifier.verify(tcoGcd)
        assertFalse(tcoGcd.blocks.flatMap { it.instructions }.any { it.opcode == DynamoOpcode.CALL_DIRECT })

        // 4. CFG simplifier jump trampoline threading & SWITCH_TABLE identical target folding
        val cfgFn = DynamoIrBuilder("cfg_t", params = listOf(DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rK = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bTramp1 = createBlock("t1")
            val bTramp2 = createBlock("t2")
            val bEnd = createBlock("end")
            switchToBlock(b0)
            loadParam(rK, 0)
            switchTable(rK, longArrayOf(1L), intArrayOf(bTramp1), bTramp1)
            switchToBlock(bTramp1)
            nop()
            jump(bTramp2)
            switchToBlock(bTramp2)
            jump(bEnd)
            switchToBlock(bEnd)
            ret(rK)
        }.build()
        val cfgOpt = DynamoCfgSimplifierPass().run(cfgFn)
        verifier.verify(cfgOpt)
        assertEquals(1, cfgOpt.blocks.size)

        // 5. DCE dead writes to unread local allocations + pool compaction + register compaction
        val dceFn = DynamoIrBuilder("dce_writes", returnType = DynamoType.I64).apply {
            val rUnusedCell = allocReg(DynamoType.Dynamic)
            val rUnusedObj = allocReg(DynamoType.Dynamic)
            val rUnusedArr = allocReg(DynamoType.Dynamic)
            val r0 = allocReg(DynamoType.I64)
            val rAns = allocReg(DynamoType.I64)
            constI64(r0, 0L)
            allocCell(rUnusedCell, r0)
            storeCell(rUnusedCell, r0)
            newObject(rUnusedObj)
            setField(rUnusedObj, "dead", r0)
            newArray(rUnusedArr)
            setIndex(rUnusedArr, r0, r0)
            constI64(rAns, 7L)
            ret(rAns)
        }.build()
        val dceOpt = DynamoModuleDcePass().run(dceFn)
        verifier.verify(dceOpt)
        assertEquals(1, dceOpt.registerCount)
        assertFalse(dceOpt.blocks[0].instructions.any { it.opcode == DynamoOpcode.STORE_CELL || it.opcode == DynamoOpcode.SET_FIELD || it.opcode == DynamoOpcode.SET_INDEX })

        // 6. PassContext interning helpers (for both fn and module, hitting new + dedup paths)
        val regex = DynamoRegexDescriptor("a+")
        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")
        val art = DynamoPrecompiledArtifactDescriptor("k", "v")
        val blob = byteArrayOf(1, 2, 3)
        val ctxMod = DynamoModule("ctx", functions = listOf(dceOpt))
        val ctx = DynamoOptimizationPassContext(
            module = ctxMod,
            level = DynamoOptimizationLevel.O1,
            intrinsics = DynamoPureIntrinsicRegistry.DEFAULT,
            knownConstants = mapOf("dce_writes" to mapOf(0 to 7L)),
            inferredTypes = mapOf("dce_writes" to mapOf(0 to DynamoType.I64)),
            functionEffects = mapOf("dce_writes" to dceOpt.effects),
            loopDepths = mapOf("dce_writes" to intArrayOf(0))
        )
        assertEquals(7L, ctx.constantOf("dce_writes", 0))
        assertTrue(ctx.hasConstant("dce_writes", 0))
        assertEquals(DynamoType.I64, ctx.typeOf("dce_writes", 0))
        assertNotNull(ctx.effectsOf("dce_writes"))
        assertEquals(0, ctx.loopDepthOf("dce_writes", 0))
        assertEquals(0, ctx.loopDepthOf("missing", 99))

        val (fn1, rIdx1) = ctx.internRegex(dceOpt, regex)
        val (fn2, rIdx2) = ctx.internRegex(fn1, regex)
        assertEquals(rIdx1, rIdx2)
        val (fn3, fIdx1) = ctx.internFormatTemplate(fn2, fmt)
        val (fn4, fIdx2) = ctx.internFormatTemplate(fn3, fmt)
        assertEquals(fIdx1, fIdx2)
        val (fn5, bIdx1) = ctx.internBytes(fn4, blob)
        val (fn6, bIdx2) = ctx.internBytes(fn5, blob.copyOf())
        assertEquals(bIdx1, bIdx2)
        val (fn7, aIdx1) = ctx.internPrecompiledArtifact(fn6, art)
        val (fn8, aIdx2) = ctx.internPrecompiledArtifact(fn7, art)
        assertEquals(aIdx1, aIdx2)

        val (m1, mr1) = ctx.internRegex(ctxMod, regex)
        val (m2, mr2) = ctx.internRegex(m1, regex)
        assertEquals(mr1, mr2)
        val (m3, mf1) = ctx.internFormatTemplate(m2, fmt)
        val (m4, mf2) = ctx.internFormatTemplate(m3, fmt)
        assertEquals(mf1, mf2)
        val (m5, mb1) = ctx.internBytes(m4, blob)
        val (m6, mb2) = ctx.internBytes(m5, blob.copyOf())
        assertEquals(mb1, mb2)
        val (m7, ma1) = ctx.internPrecompiledArtifact(m6, art)
        val (m8, ma2) = ctx.internPrecompiledArtifact(m7, art)
        assertEquals(ma1, ma2)

        // 7. O1 pipeline + custom phases + namespace rewriting + legacy DynamoIrOptimizer(level)
        val nsMod = m8.copy(
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "ns",
                    functions = listOf(dceOpt),
                    classes = listOf(implCls),
                    enums = listOf(DynamoEnumDecl("E", methods = listOf(DynamoMethodDecl("em", function = implFn))))
                )
            )
        )
        val dummyPre = object : DynamoIrOptimizationPass {
            override val id = "dummy.pre"
            override val phase = DynamoOptimizationPhase.PRE_SIMPLIFY
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext) = module
        }
        val dummyFinal = object : DynamoIrOptimizationPass {
            override val id = "dummy.final"
            override val phase = DynamoOptimizationPhase.FINAL_CLEANUP
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext) = module
        }
        val o1Res = DynamoOptimizationPipeline(
            level = DynamoOptimizationLevel.O1,
            customPasses = listOf(dummyPre, dummyFinal)
        ).optimizeModule(nsMod)
        verifier.verifyModule(o1Res)

        val o3Single = DynamoIrOptimizer().optimizeFunction(dceOpt, DynamoOptimizationLevel.O3)
        verifier.verify(o3Single)

        // 8. LICM new preheader insertion (2 outside preds) + GET_STATIC / GET_FIELD / LOAD_ENV / pure CALL_DIRECT hoisting + aliasing store blocking
        val pureHelper = DynamoIrBuilder("licm_pure", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rx = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val ro = allocReg(DynamoType.I64)
            loadParam(rx, 0)
            constI64(r1, 1L)
            addI64(ro, rx, r1)
            ret(ro)
        }.build()
        val licmFn = DynamoIrBuilder(
            "licm_preheader",
            params = listOf(DynamoParamDecl("cond", DynamoType.Bool), DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.I64
        ).apply {
            val rCond = allocReg(DynamoType.Bool)
            val rN = allocReg(DynamoType.I64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rAcc = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rSt = allocReg(DynamoType.I64)
            val rFd = allocReg(DynamoType.I64)
            val rEnv = allocReg(DynamoType.I64)
            val rPure = allocReg(DynamoType.I64)

            val b0 = createBlock("entry")
            val bP1 = createBlock("p1")
            val bP2 = createBlock("p2")
            val bHead = createBlock("head")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(b0)
            loadParam(rCond, 0)
            loadParam(rN, 1)
            loadParam(rObj, 2)
            constI64(rOne, 1L)
            branchIfTrue(rCond, bP1, bP2)

            switchToBlock(bP1)
            constI64(rI, 0L)
            constI64(rAcc, 0L)
            jump(bHead)

            switchToBlock(bP2)
            constI64(rI, 1L)
            constI64(rAcc, 2L)
            jump(bHead)

            switchToBlock(bHead)
            getStatic(rSt, "G.inv")
            getField(rFd, rObj, "invField")
            loadEnv(rEnv, "invEnv")
            cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCmp, bBody, bExit)

            switchToBlock(bBody)
            setField(rObj, "otherField", rI)
            addI64(rAcc, rAcc, rSt)
            addI64(rAcc, rAcc, rFd)
            addI64(rAcc, rAcc, rEnv)
            addI64(rI, rI, rOne)
            jump(bHead)

            switchToBlock(bExit)
            callDirect(rPure, "licm_pure", intArrayOf(rN))
            addI64(rAcc, rAcc, rPure)
            ret(rAcc)
        }.build()

        val licmMod = DynamoEffectAnalyzer().analyzeModule(DynamoModule("licm_m", functions = listOf(pureHelper, licmFn)))
        val licmOpt = DynamoLicmPass().runModule(licmMod)
        verifier.verifyModule(licmOpt)
        val optLicmFn = licmOpt.functions.first { it.id == "licm_preheader" }
        assertTrue(optLicmFn.blocks.any { it.label.startsWith("preheader_") && it.instructions.any { ins -> ins.opcode == DynamoOpcode.GET_STATIC } })
    }
}
