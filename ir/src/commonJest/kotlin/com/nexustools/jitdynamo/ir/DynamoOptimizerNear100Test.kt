package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoCfgSimplifierPass
import com.nexustools.jitdynamo.ir.opt.DynamoConstantPrecomputerPass
import com.nexustools.jitdynamo.ir.opt.DynamoDevirtualizerPass
import com.nexustools.jitdynamo.ir.opt.DynamoEffectAnalyzer
import com.nexustools.jitdynamo.ir.opt.DynamoEscapeAnalysisPass
import com.nexustools.jitdynamo.ir.opt.DynamoFunctionInlinerPass
import com.nexustools.jitdynamo.ir.opt.DynamoGvnCsePass
import com.nexustools.jitdynamo.ir.opt.DynamoIpsccpPass
import com.nexustools.jitdynamo.ir.opt.DynamoLicmPass
import com.nexustools.jitdynamo.ir.opt.DynamoModuleDcePass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoTailCallOptimizerPass
import com.nexustools.jitdynamo.ir.opt.DynamoTypeSpecializerPass
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoOptimizerNear100Suite = jestSuite("DynamoOptimizerNear100Test") {
    val verifier = DynamoIrVerifier()

    it("ipsccpCoversEnumsClosuresFinallyAndAllTypedPredicates") {
        val closureTarget = DynamoIrBuilder("closure_fn", params = listOf(DynamoParamDecl("p", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rP = allocReg(DynamoType.I64)
            loadParam(rP, 0)
            ret(rP)
        }.build().copy(isExported = false, visibility = DynamoVisibility.PRIVATE)

        val enumMethod = DynamoIrBuilder("MyEnum.val", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 1L); ret(r)
        }.build()
        val enumStatic = DynamoIrBuilder("MyEnum.create", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 2L); ret(r)
        }.build()
        val myEnum = DynamoEnumDecl(
            name = "MyEnum",
            entries = listOf(DynamoEnumEntryDecl("A", 0)),
            methods = listOf(DynamoMethodDecl("val", function = enumMethod)),
            staticMethods = listOf(DynamoMethodDecl("create", function = enumStatic))
        )

        val ctorFn = DynamoIrBuilder("Boxed.init", returnType = DynamoType.Void).apply { retVoid() }.build()
        val staticClsFn = DynamoIrBuilder("Boxed.staticM", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 9L); ret(r)
        }.build()
        val cls = DynamoClassDecl(
            name = "Boxed",
            constructors = listOf(DynamoConstructorDecl(function = ctorFn)),
            staticMethods = listOf(DynamoMethodDecl("staticM", function = staticClsFn))
        )

        val internalCalc = DynamoIrBuilder(
            "internal_calc",
            params = listOf(
                DynamoParamDecl("i8", DynamoType.I8),
                DynamoParamDecl("u8", DynamoType.U8),
                DynamoParamDecl("i16", DynamoType.I16),
                DynamoParamDecl("f32", DynamoType.F32)
            ),
            returnType = DynamoType.I64
        ).apply {
            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rF32 = allocReg(DynamoType.F32)
            val rTmp = allocReg(DynamoType.I64)
            val rFTmp = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.Bool)
            loadParam(rI8, 0)
            loadParam(rU8, 1)
            loadParam(rI16, 2)
            loadParam(rF32, 3)
            negI64(rTmp, rI8)
            convI32ToI64(rTmp, rU8)
            convI64ToI32(rTmp, rI16)
            subI64(rTmp, rI8, rU8)
            mulI64(rTmp, rTmp, rI16)
            divI64(rTmp, rTmp, rU8)
            remI64(rTmp, rTmp, rU8)
            andI64(rTmp, rTmp, rU8)
            orI64(rTmp, rTmp, rU8)
            xorI64(rTmp, rTmp, rU8)
            shlI64(rTmp, rU8, rI8)
            shrI64(rTmp, rTmp, rI8)
            ushrI64(rTmp, rTmp, rI8)
            for (pred in DynamoCmpPredicate.entries) {
                cmpI64(rB, rI8, rU8, pred)
                cmpF64(rB, rF32, rF32, pred)
            }
            addF64(rFTmp, rF32, rF32)
            subF64(rFTmp, rFTmp, rF32)
            mulF64(rFTmp, rFTmp, rF32)
            divF64(rFTmp, rFTmp, rF32)
            remF64(rFTmp, rFTmp, rF32)
            convF64ToI64(rTmp, rFTmp)
            addI64(rTmp, rTmp, rI8)
            ret(rTmp)
        }.build().copy(isExported = false, visibility = DynamoVisibility.INTERNAL)

        val driver = DynamoIrBuilder(
            "ipsccp_driver",
            params = listOf(DynamoParamDecl("dynInt", DynamoType.I64), DynamoParamDecl("dynAny", DynamoType.Dynamic)),
            returnType = DynamoType.I64
        ).apply {
            val rDynInt = allocReg(DynamoType.I64)
            val rDynAny = allocReg(DynamoType.Dynamic)
            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rF32 = allocReg(DynamoType.F32)
            val rCalc = allocReg(DynamoType.I64)
            val rSw = allocReg(DynamoType.I64)
            val rFalse = allocReg(DynamoType.Bool)
            val rBytes = allocReg(DynamoType.Ref("ByteArray"))
            val rStr = allocReg(DynamoType.Str)
            val rClosure = allocReg(DynamoType.Dynamic)
            val rInst = allocReg(DynamoType.Ref("Boxed"))
            val rNull = allocReg(DynamoType.Dynamic)
            val rZero = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)

            val b0 = createBlock("b0")
            val bSw1 = createBlock("sw1")
            val bSw2 = createBlock("sw2")
            val bGuardNull = createBlock("gnull")
            val bGuardGen = createBlock("ggen")
            val bCatch = createBlock("catch")
            val bFin = createBlock("finally")

            switchToBlock(b0)
            loadParam(rDynInt, 0)
            loadParam(rDynAny, 1)
            constI64(rI8, 2L)
            constI64(rU8, 3L)
            constI64(rI16, 4L)
            constF64(rF32, 2.5)
            callDirect(rCalc, "internal_calc", intArrayOf(rI8, rU8, rI16, rF32))
            constStr(rStr, "hi")
            callDirect(rBytes, "utf8.encode", intArrayOf(rStr))
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rStr, argRegs = intArrayOf(rStr, rBytes)))
            makeClosure(rClosure, "closure_fn", intArrayOf(rI8))
            newInstance(rInst, "Boxed", intArrayOf())
            constNull(rNull)
            constBool(rFalse, false)
            branchIfFalse(rFalse, bSw1, bSw2)

            switchToBlock(bSw1)
            constI64(rSw, 10L)
            switchTable(rSw, longArrayOf(10L, 20L), intArrayOf(bGuardNull, bSw2), bSw2)

            switchToBlock(bSw2)
            switchTable(rDynInt, longArrayOf(1L), intArrayOf(bGuardNull), bGuardGen)

            switchToBlock(bGuardNull)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rNull, srcA = rNull, typeArg = DynamoType.Nullable(DynamoType.Str), targetBlock = bGuardGen, falseBlock = bCatch))

            switchToBlock(bGuardGen)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rDynAny, srcA = rDynAny, typeArg = DynamoType.GenericRef("List", listOf(DynamoType.I64)), targetBlock = bCatch, falseBlock = bFin))

            switchToBlock(bCatch)
            catchException(rErr)
            constI64(rZero, 0L)
            divI64(rCalc, rCalc, rZero)
            ret(rCalc)

            switchToBlock(bFin)
            ret(rCalc)

            addTryRegion(bGuardNull, bCatch, bCatch, finallyBlock = bFin, catchReg = rErr)
        }.build().copy(isExported = true)

        val mod = DynamoModule(
            name = "ipsccp_ext",
            classes = listOf(cls),
            enums = listOf(myEnum),
            functions = listOf(closureTarget, internalCalc, driver),
            exports = listOf("ipsccp_driver")
        )
        val analyzed = DynamoEffectAnalyzer().analyzeModule(mod)
        val after = DynamoIpsccpPass().runModule(analyzed)
        verifier.verifyModule(after)
    }

    it("constantPrecomputerCoversAllSubByteNormalizationsComparisonsAndBytesSinks") {
        val pureAllCmp = DynamoIrBuilder(
            "pure_all_cmp",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I8),
                DynamoParamDecl("b", DynamoType.U8),
                DynamoParamDecl("c", DynamoType.I16),
                DynamoParamDecl("d", DynamoType.F32),
                DynamoParamDecl("blob", DynamoType.Ref("ByteArray"))
            ),
            returnType = DynamoType.Bool
        ).apply {
            val rA = allocReg(DynamoType.I8)
            val rB = allocReg(DynamoType.U8)
            val rC = allocReg(DynamoType.I16)
            val rD = allocReg(DynamoType.F32)
            val rBlob = allocReg(DynamoType.Ref("ByteArray"))
            val rCopy = allocReg(DynamoType.I64)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rNull = allocReg(DynamoType.Dynamic)

            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            switchToBlock(b0)
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rC, 2)
            loadParam(rD, 3)
            loadParam(rBlob, 4)
            move(rCopy, rA)
            for (pred in DynamoCmpPredicate.entries) {
                cmpI64(rBool, rCopy, rB, pred)
                cmpF64(rBool, rD, rD, pred)
            }
            constStr(rStr, "ok")
            constNull(rNull)
            branchIfTrue(rBlob, b1, b2)

            switchToBlock(b1)
            branchIfTrue(rStr, b2, b2)

            switchToBlock(b2)
            ret(rBool)
        }.build()

        val ctfeExtras = DynamoIrBuilder(
            "ctfe_extras",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.Str
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val rMoved = allocReg(DynamoType.I32)
            val rBool = allocReg(DynamoType.Bool)
            val rF64 = allocReg(DynamoType.F64)
            val rStr = allocReg(DynamoType.Str)
            val rBlob = allocReg(DynamoType.Ref("ByteArray"))
            val rConcat = allocReg(DynamoType.Str)

            loadParam(rX, 0)
            move(rMoved, rX)
            unbox(rBool, rMoved, DynamoType.Bool)
            unbox(rF64, rMoved, DynamoType.F64)
            unbox(rStr, rBool, DynamoType.Str)
            constStr(rStr, "z")
            callDirect(rBlob, "utf8.encode", intArrayOf(rStr))
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rConcat, argRegs = intArrayOf(rStr, rF64, rBool)))
            ret(rConcat)
        }.build()

        val bytesArrayConsumer = DynamoIrBuilder(
            "bytes_arr_fn",
            params = listOf(DynamoParamDecl("b", DynamoType.ArrayOf(DynamoType.I32))),
            returnType = DynamoType.I64
        ).apply {
            val rB = allocReg(DynamoType.ArrayOf(DynamoType.I32))
            val r0 = allocReg(DynamoType.I64)
            loadParam(rB, 0)
            constI64(r0, 0L)
            ret(r0)
        }.build()

        val driver = DynamoIrBuilder("precomp_driver", params = listOf(DynamoParamDecl("dyn", DynamoType.Str)), returnType = DynamoType.I64).apply {
            val rDyn = allocReg(DynamoType.Str)
            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rF32 = allocReg(DynamoType.F32)
            val rI32 = allocReg(DynamoType.I32)
            val rBool = allocReg(DynamoType.Bool)
            val rS1 = allocReg(DynamoType.Str)
            val rS2 = allocReg(DynamoType.Str)
            val rS3 = allocReg(DynamoType.Str)
            val rS4 = allocReg(DynamoType.Str)
            val rBlob = allocReg(DynamoType.Ref("ByteArray"))
            val rRes = allocReg(DynamoType.Bool)
            val rCat = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.I64)

            val bEntry = createBlock("entry")
            val bDead = createBlock("dead")
            val bCatch = createBlock("catch")

            switchToBlock(bEntry)
            loadParam(rDyn, 0)
            constI64(rI8, 300L)
            constI64(rU8, -1L)
            constI64(rI16, 70000L)
            constF64(rF32, 1.5)
            constI32(rI32, 1)
            constStr(rS1, "hi")
            callDirect(rBlob, "utf8.encode", intArrayOf(rS1))
            callDirect(rRes, "pure_all_cmp", intArrayOf(rI8, rU8, rI16, rF32, rBlob))
            callDirect(rCat, "ctfe_extras", intArrayOf(rI32))
            constStr(rS2, ":")
            emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = rCat, argRegs = intArrayOf(rDyn, rS2, rDyn)))
            constStr(rS3, "sink_bytes")
            callDirect(rOut, "bytes_arr_fn", intArrayOf(rS3))
            constStr(rS4, "sink_bytes2")
            unbox(rBlob, rS4, DynamoType.Ref("ByteArray"))
            constF64(rF32, 0.0)
            branchIfTrue(rF32, bDead, bCatch)

            switchToBlock(bDead)
            constBool(rBool, false)
            ret(rOut)

            switchToBlock(bCatch)
            ret(rOut)

            addTryRegion(bEntry, bEntry, bCatch)
        }.build().copy(isExported = true)

        val mod = DynamoModule("pc_ext", functions = listOf(pureAllCmp, bytesArrayConsumer, driver))
        val analyzed = DynamoEffectAnalyzer().analyzeModule(mod)
        val withCtfeExtras = analyzed.copy(
            functions = analyzed.functions + ctfeExtras.copy(effects = DynamoFunctionEffects(isPure = true, isNoThrow = true))
        )
        val precomp = DynamoConstantPrecomputerPass().runModule(withCtfeExtras)
        verifier.verifyModule(precomp)

        val optDriver = precomp.functions.first { it.id == "precomp_driver" }
        expect(optDriver.constantPool.strings.contains("z1.0true")).toBe(true)
        expect(optDriver.blocks[0].instructions.count { it.opcode == DynamoOpcode.CONST_BYTES } >= 2).toBe(true)
    }

    it("inlinerAndDceCoverTryRegionsPoolRemapsAndDynamicCalls") {
        val regex = DynamoRegexDescriptor("^[0-9]+$")
        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%d")
        val art = DynamoPrecompiledArtifactDescriptor("lut", "v1")
        val blob = byteArrayOf(4, 5, 6)

        val richCallee = DynamoIrBuilder(
            "rich_callee",
            params = listOf(DynamoParamDecl("a", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            val rA = allocReg(DynamoType.I64)
            val rOpt = allocReg(DynamoType.Dynamic)
            val rF = allocReg(DynamoType.F64)
            val rS = allocReg(DynamoType.Str)
            val rB = allocReg(DynamoType.Ref("ByteArray"))
            val rRx = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rArt = allocReg(DynamoType.Dynamic)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val bSw1 = createBlock("sw1")
            val bCatch = createBlock("catch")

            switchToBlock(b0)
            loadParam(rA, 0)
            loadParam(rOpt, 1)
            constF64(rF, 3.14)
            constStr(rS, "ok")
            emit(DynamoInstruction(DynamoOpcode.CONST_BYTES, dst = rB, constIndex = 0))
            emit(DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = rRx, constIndex = 0))
            emit(DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = rFmt, constIndex = 0))
            emit(DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = rArt, constIndex = 0))
            switchTable(rA, longArrayOf(1L), intArrayOf(bSw1), bSw1)

            switchToBlock(bSw1)
            retVoid()

            switchToBlock(bCatch)
            catchException(rErr)
            retVoid()

            addTryRegion(b0, bSw1, bCatch, catchReg = rErr)
        }.build().let { fn ->
            fn.copy(
                constantPool = DynamoConstantPool(
                    ints = fn.constantPool.ints,
                    doubles = fn.constantPool.doubles,
                    strings = fn.constantPool.strings,
                    symbols = fn.constantPool.symbols,
                    byteBlobs = arrayOf(blob),
                    regexDescriptors = arrayOf(regex),
                    formatTemplates = arrayOf(fmt),
                    precompiledArtifacts = arrayOf(art)
                )
            )
        }

        val throwingTryCallee = DynamoIrBuilder("throw_try", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val bCatch = createBlock("c")
            switchToBlock(b0)
            constI64(r, 1L)
            throwEx(r)
            switchToBlock(bCatch)
            catchException(rErr)
            ret(r)
            addTryRegion(b0, b0, bCatch, catchReg = rErr)
        }.build()

        val leafD = DynamoIrBuilder("leaf_d", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 5L); ret(r)
        }.build()
        val midC = DynamoIrBuilder("mid_c", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); callDirect(r, "leaf_d"); ret(r)
        }.build()
        val midB = DynamoIrBuilder("mid_b", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); callDirect(r, "mid_c"); ret(r)
        }.build()

        val extraArgCallee = DynamoIrBuilder("extra_arg_callee", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 2L); ret(r)
        }.build()

        val caller = DynamoIrBuilder("inliner_caller", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rX = allocReg(DynamoType.I64)
            val rVoidRes = allocReg(DynamoType.Dynamic)
            val rChain = allocReg(DynamoType.I64)
            val rDynRes = allocReg(DynamoType.Dynamic)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val bTry = createBlock("try")
            val bSw = createBlock("sw")
            val bCatch = createBlock("catch")
            val bAfter = createBlock("after")

            switchToBlock(b0)
            loadParam(rX, 0)
            callDirect(rVoidRes, "rich_callee", intArrayOf(rX))
            callDirect(rChain, "extra_arg_callee", intArrayOf(rX))
            callDirect(rChain, "mid_b")
            switchTable(rX, longArrayOf(1L), intArrayOf(bTry), bAfter)

            switchToBlock(bTry)
            callDirect(rChain, "throw_try")
            jump(bSw)

            switchToBlock(bSw)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rX, srcA = rX, typeArg = DynamoType.I64, targetBlock = bAfter, falseBlock = bAfter))

            switchToBlock(bCatch)
            catchException(rErr)
            ret(rX)

            switchToBlock(bAfter)
            callDynamic(rDynRes, rVoidRes, intArrayOf(rX))
            ret(rChain)

            addTryRegion(bTry, bSw, bCatch, catchReg = rErr)
        }.build().copy(isExported = true)

        val internalKeptByDyn = DynamoIrBuilder("internal_kept", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 8L); ret(r)
        }.build().copy(isExported = false, visibility = DynamoVisibility.INTERNAL)

        val mod = DynamoModule(
            name = "inl_dce",
            functions = listOf(richCallee, extraArgCallee, throwingTryCallee, leafD, midC, midB, caller, internalKeptByDyn),
            exports = listOf("inliner_caller")
        )
        val analyzed = DynamoEffectAnalyzer().analyzeModule(mod)
        val inlined = DynamoFunctionInlinerPass(maxInlineDepth = 2).runModule(analyzed)
        verifier.verifyModule(inlined)

        val inlCaller = inlined.functions.first { it.id == "inliner_caller" }
        expect(inlCaller.constantPool.regexDescriptors.isNotEmpty()).toBe(true)
        expect(inlCaller.constantPool.formatTemplates.isNotEmpty()).toBe(true)
        expect(inlCaller.constantPool.precompiledArtifacts.isNotEmpty()).toBe(true)
        expect(inlCaller.constantPool.byteBlobs.isNotEmpty()).toBe(true)
        expect(inlCaller.tryRegions.size >= 2).toBe(true)

        val dceOnlyRich = DynamoModuleDcePass().run(richCallee)
        verifier.verify(dceOnlyRich)
        expect(dceOnlyRich.constantPool.byteBlobs.size).toBe(0)
        expect(dceOnlyRich.constantPool.regexDescriptors.size).toBe(0)
        expect(dceOnlyRich.constantPool.formatTemplates.size).toBe(0)
        expect(dceOnlyRich.constantPool.precompiledArtifacts.size).toBe(0)

        val dceKeep = DynamoModuleDcePass().runModule(inlined, pruneInternalFunctions = false)
        verifier.verifyModule(dceKeep)
        val dcePrune = DynamoModuleDcePass().runModule(inlined, pruneInternalFunctions = true)
        expect(dcePrune.functions.any { it.id == "internal_kept" }).toBe(true)
    }

    it("cfgSimplifierLicmEscapeTcoDevirtAndLegacyOptimizerEdgeCases") {
        val cfgEdgeFn = DynamoIrBuilder("cfg_edge", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rX = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val bTramp = createBlock("tramp")
            val bCatch = createBlock("catch")
            val bFin = createBlock("fin")

            switchToBlock(b0)
            loadParam(rX, 0)
            divI64(rOut, rX, rX)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rOut, srcA = rX, typeArg = DynamoType.I64, targetBlock = bTramp, falseBlock = bTramp))

            switchToBlock(bTramp)
            jump(bFin)

            switchToBlock(bCatch)
            catchException(rErr)
            ret(rX)

            switchToBlock(bFin)
            ret(rOut)

            addTryRegion(b0, b0, catchBlock = bTramp, finallyBlock = bTramp, catchReg = rErr)
        }.build()
        val cfgOpt = DynamoCfgSimplifierPass().run(cfgEdgeFn)
        verifier.verify(cfgOpt)
        expect(cfgOpt.tryRegions[0].finallyBlock).toBe(cfgOpt.tryRegions[0].catchBlock)

        val licmBlocked = DynamoIrBuilder(
            "licm_blocked",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("obj", DynamoType.Dynamic)),
            returnType = DynamoType.I64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rI = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rSt = allocReg(DynamoType.I64)
            val rFd = allocReg(DynamoType.I64)
            val rEnv = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bSw = createBlock("sw")
            val bHead = createBlock("head")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(b0)
            loadParam(rN, 0)
            loadParam(rObj, 1)
            constI64(rI, 0L)
            constI64(r1, 1L)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rN, srcA = rN, typeArg = DynamoType.I64, targetBlock = bHead, falseBlock = bSw))

            switchToBlock(bSw)
            switchTable(rN, longArrayOf(5L), intArrayOf(bHead), bHead)

            switchToBlock(bHead)
            cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCmp, bBody, bExit)

            switchToBlock(bBody)
            getStatic(rSt, "G.s")
            setStatic("G.s", r1)
            getField(rFd, rObj, "f")
            setPropIc(rObj, "f", r1)
            loadEnv(rEnv, "ev")
            storeEnv("ev", r1)
            callDirect(rSt, "unknown_impure", intArrayOf())
            addI64(rI, rI, r1)
            jump(bHead)

            switchToBlock(bExit)
            ret(rI)
        }.build()
        val licmRes = DynamoLicmPass().run(licmBlocked)
        verifier.verify(licmRes)

        val escMixed = DynamoIrBuilder(
            "esc_mixed",
            params = listOf(DynamoParamDecl("dynIdx", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rIdx = allocReg(DynamoType.I64)
            val rOobIdx = allocReg(DynamoType.I64)
            val rArrDyn = allocReg(DynamoType.Dynamic)
            val rArrOob = allocReg(DynamoType.Dynamic)
            val rObjRet = allocReg(DynamoType.Dynamic)
            val rCellEsc = allocReg(DynamoType.Dynamic)
            val rVal = allocReg(DynamoType.Dynamic)
            loadParam(rIdx, 0)
            constI64(rOobIdx, 100L)
            newArray(rArrDyn, intArrayOf(rIdx))
            setIndex(rArrDyn, rIdx, rIdx)
            getIndex(rVal, rArrDyn, rIdx)
            newArray(rArrOob, intArrayOf(rIdx))
            getIndex(rVal, rArrOob, rOobIdx)
            allocCell(rCellEsc, rVal)
            storeCell(rCellEsc, rVal)
            newObject(rObjRet)
            setField(rObjRet, "cell", rCellEsc)
            ret(rObjRet)
        }.build()
        val escMixedOpt = DynamoEscapeAnalysisPass().run(escMixed)
        verifier.verify(escMixedOpt)
        expect(escMixedOpt.blocks[0].instructions.any { it.opcode == DynamoOpcode.NEW_OBJECT }).toBe(true)

        val escUnreadProto = DynamoIrBuilder(
            "esc_unread_proto",
            returnType = DynamoType.Dynamic
        ).apply {
            val rObjProto = allocReg(DynamoType.Dynamic)
            val rOutProto = allocReg(DynamoType.Dynamic)
            newObject(rObjProto)
            getPropIc(rOutProto, rObjProto, "toString")
            ret(rOutProto)
        }.build()
        val escUnreadProtoOpt = DynamoEscapeAnalysisPass().run(escUnreadProto)
        verifier.verify(escUnreadProtoOpt)
        expect(escUnreadProtoOpt.blocks[0].instructions.any { it.opcode == DynamoOpcode.NEW_OBJECT }).toBe(true)

        val escWrittenDom = DynamoIrBuilder(
            "esc_written_dom",
            returnType = DynamoType.Dynamic
        ).apply {
            val rObjDom = allocReg(DynamoType.Dynamic)
            val rValDom = allocReg(DynamoType.I64)
            val rOutDom = allocReg(DynamoType.Dynamic)
            constI64(rValDom, 42L)
            newObject(rObjDom)
            setPropIc(rObjDom, "x", rValDom)
            getPropIc(rOutDom, rObjDom, "x")
            ret(rOutDom)
        }.build()
        val escWrittenDomOpt = DynamoEscapeAnalysisPass().run(escWrittenDom)
        verifier.verify(escWrittenDomOpt)
        expect(escWrittenDomOpt.blocks[0].instructions.none { it.opcode == DynamoOpcode.NEW_OBJECT }).toBe(true)

        val voidTail = DynamoIrBuilder("void_tail", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.Void).apply {
            val rN = allocReg(DynamoType.I64)
            val r0 = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rNext = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bEnd = createBlock("end")
            val bRec = createBlock("rec")
            switchToBlock(b0)
            loadParam(rN, 0)
            constI64(r0, 0L)
            cmpI64(rCmp, rN, r0, DynamoCmpPredicate.LE)
            branchIfTrue(rCmp, bEnd, bRec)
            switchToBlock(bEnd)
            retVoid()
            switchToBlock(bRec)
            constI64(r1, 1L)
            subI64(rNext, rN, r1)
            emit(DynamoInstruction(DynamoOpcode.CALL_DIRECT, dst = -1, symbolIndex = addSymbol("void_tail"), argRegs = intArrayOf(rNext)))
            retVoid()
        }.build()
        val tcoVoid = DynamoTailCallOptimizerPass().run(voidTail)
        verifier.verify(tcoVoid)
        expect(tcoVoid.blocks.flatMap { it.instructions }.any { it.opcode == DynamoOpcode.CALL_DIRECT }).toBe(false)

        val openCls = DynamoClassDecl(
            name = "OpenCls",
            modifiers = setOf(DynamoModifier.OPEN),
            methods = listOf(
                DynamoMethodDecl(
                    "privHelper",
                    visibility = DynamoVisibility.PRIVATE,
                    function = DynamoIrBuilder("OpenCls.privHelper", returnType = DynamoType.I64).apply {
                        val rSelf = allocReg(DynamoType.Ref("OpenCls"))
                        val r1 = allocReg(DynamoType.I64)
                        loadThis(rSelf)
                        constI64(r1, 1L)
                        ret(r1)
                    }.build()
                )
            )
        )
        val finalNoField = DynamoClassDecl(
            name = "FinalBag",
            modifiers = setOf(DynamoModifier.FINAL)
        )
        val dvUser = DynamoIrBuilder(
            "dv_user",
            params = listOf(DynamoParamDecl("o", DynamoType.Ref("OpenCls")), DynamoParamDecl("f", DynamoType.Ref("FinalBag"))),
            returnType = DynamoType.I64
        ).apply {
            val rO = allocReg(DynamoType.Ref("OpenCls"))
            val rF = allocReg(DynamoType.Ref("FinalBag"))
            val r1 = allocReg(DynamoType.I64)
            val r2 = allocReg(DynamoType.I64)
            loadParam(rO, 0)
            loadParam(rF, 1)
            callVirtual(r1, rO, "privHelper")
            callVirtual(r2, rO, "privHelper")
            setPropIc(rF, "dynProp", r1)
            getPropIc(r1, rF, "dynProp")
            addI64(r1, r1, r2)
            ret(r1)
        }.build().copy(isExported = true)
        val dvMod = DynamoDevirtualizerPass().runModule(DynamoModule("dv2", classes = listOf(openCls, finalNoField), functions = listOf(dvUser)))
        verifier.verifyModule(dvMod)
        expect(dvMod.functions.any { it.id.endsWith("\$devirt") }).toBe(true)

        val nested = DynamoIrBuilder("nested_fn", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 3L); ret(r)
        }.build()
        val legacyFn = DynamoIrBuilder("legacy_all", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.Bool).apply {
            val rX = allocReg(DynamoType.I64)
            val r0 = allocReg(DynamoType.I64)
            val rNeg1 = allocReg(DynamoType.I64)
            val rF1 = allocReg(DynamoType.F64)
            val rF2 = allocReg(DynamoType.F64)
            val rT = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.Bool)
            loadParam(rX, 0)
            constI64(r0, 0L)
            constI64(rNeg1, -1L)
            mulI64(rT, rX, r0)
            remI64(rT, rX, rNeg1)
            andI64(rT, rX, r0)
            orI64(rT, rX, rNeg1)
            constF64(rF1, 1.0)
            constF64(rF2, 2.0)
            for (pred in DynamoCmpPredicate.entries) {
                cmpI64(rB, r0, rNeg1, pred)
                cmpF64(rB, rF1, rF2, pred)
            }
            addNestedFunction(nested)
            ret(rB)
        }.build()
        val legacyOpt = DynamoOptimizationPipeline().optimizeFunction(legacyFn)
        verifier.verify(legacyOpt)
        val modOpt = DynamoOptimizationPipeline().optimizeModule(DynamoModule("leg", functions = listOf(legacyFn)))
        verifier.verifyModule(modOpt)
        val modOptO2 = DynamoOptimizationPipeline(DynamoOptimizationLevel.O2).optimizeModule(
            DynamoModule("leg2", functions = listOf(legacyFn)),
        )
        verifier.verifyModule(modOptO2)
    }

    it("irBuilderUtilityMethodsAndGvnFloatAndConstCseCoverage") {
        val b = DynamoIrBuilder("builder_cov", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.F64)
        expect(b.blockCount).toBe(0)
        val rX = b.allocReg(DynamoType.I64)
        expect(b.regType(rX)).toEqual(DynamoType.I64)
        b.setRegType(rX, DynamoType.I64)
        val dIdx = b.addDouble(2.0)
        expect(b.addDouble(2.0)).toBe(dIdx)
        val entry = b.currentBlock()
        expect(b.blockHasTerminator(entry)).toBe(false)
        val rF1 = b.allocReg(DynamoType.F64)
        val rF2 = b.allocReg(DynamoType.F64)
        val rF3 = b.allocReg(DynamoType.F64)
        val rF4 = b.allocReg(DynamoType.F64)
        val rB = b.allocReg(DynamoType.Bool)
        val rS1 = b.allocReg(DynamoType.Str)
        val rS2 = b.allocReg(DynamoType.Str)
        val rN1 = b.allocReg(DynamoType.Dynamic)
        val rN2 = b.allocReg(DynamoType.Dynamic)
        val rI1 = b.allocReg(DynamoType.I32)
        val rI2 = b.allocReg(DynamoType.I32)
        b.loadParam(rX, 0)
        b.constI32(rI1, 5)
        b.constI32(rI2, 5)
        b.constNull(rN1)
        b.constNull(rN2)
        b.constStr(rS1, "dup")
        b.constStr(rS2, "dup")
        b.constF64(rF1, 4.0)
        b.constF64(rF2, 2.0)
        b.subF64(rF3, rF1, rF2)
        b.subF64(rF4, rF1, rF2)
        b.divF64(rF3, rF1, rF2)
        b.divF64(rF4, rF1, rF2)
        b.remF64(rF3, rF1, rF2)
        b.remF64(rF4, rF1, rF2)
        b.negF64(rF3, rF1)
        b.negF64(rF4, rF1)
        b.cmpF64(rB, rF1, rF2, DynamoCmpPredicate.EQ)
        b.cmpF64(rB, rF2, rF1, DynamoCmpPredicate.EQ)
        b.dynInstanceOf(rB, rN1, typeName = "Foo")
        b.subI64(rX, rX, rX)
        b.remI64(rX, rX, rI1)
        b.andI64(rX, rX, rI1)
        b.orI64(rX, rX, rI1)
        b.shlI64(rX, rX, rI1)
        b.shrI64(rX, rX, rI1)
        b.ushrI64(rX, rX, rI1)
        b.convI64ToI32(rI1, rX)
        b.addTryRegion(DynamoTryRegion(entry, entry, entry))
        b.ret(rF4)
        expect(b.blockHasTerminator(entry)).toBe(true)

        val built = b.build()
        verifier.verify(built)
        val gvn = DynamoGvnCsePass().run(built.copy(tryRegions = emptyList()))
        verifier.verify(gvn)
        expect(gvn.blocks[0].instructions.any { it.opcode == DynamoOpcode.MOVE }).toBe(true)
    }
}
