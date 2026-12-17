package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoCfgSimplifierPass
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoConstantPoolSession
import com.nexustools.jitdynamo.ir.opt.DynamoConstantPrecomputerPass
import com.nexustools.jitdynamo.ir.opt.DynamoDevirtualizerPass
import com.nexustools.jitdynamo.ir.opt.DynamoEffectAnalyzer
import com.nexustools.jitdynamo.ir.opt.DynamoEscapeAnalysisPass
import com.nexustools.jitdynamo.ir.opt.DynamoFunctionInlinerPass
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
import com.nexustools.jitdynamo.ir.opt.FunctionAnalysisCache
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val irOptimizerPassesNear100CoverageTestSuite = jestSuite("IrOptimizerPassesNear100CoverageTest") {
    val verifier = DynamoIrVerifier()
    val emptyFn = DynamoFunctionDecl("empty_shared", "empty_shared", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
    val art = DynamoPrecompiledArtifactDescriptor("k", "art_1", mapOf("v" to 1))
    val rx = DynamoRegexDescriptor("a+", "i")
    val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%d")

    it("exercisesPipelineAllPhasesLevelsContextHelpersAndIntrinsicRegistry") {
        // 1. Test DynamoPureIntrinsicRegistry mutable/immutable, math/str/utf8 edge cases
        val reg = DynamoPureIntrinsicRegistry.DEFAULT.withIntrinsic("custom.tag") { _, _ ->
            DynamoConstantEvalResult.Value("tagged")
        }
        reg.register("custom.mut", isPure = true) { _, args ->
            DynamoConstantEvalResult.Value(args.size)
        }
        expect(reg.evaluate("custom.tag", emptyList())).toEqual(DynamoConstantEvalResult.Value("tagged"))
        expect(reg.evaluate("custom.mut", listOf(1, 2))).toEqual(DynamoConstantEvalResult.Value(2))

        // math.min / math.max across Long, Int, Double/Float, and invalid args
        expect(reg.evaluate("math.min", listOf(10L, 3L))).toEqual(DynamoConstantEvalResult.Value(3L))
        expect(reg.evaluate("math.min", listOf(10, 3.5))).toEqual(DynamoConstantEvalResult.Value(3.5))
        expect(reg.evaluate("math.min", listOf(10L, 20))).toEqual(DynamoConstantEvalResult.Value(10L))
        expect(reg.evaluate("math.max", listOf(10L, 3L))).toEqual(DynamoConstantEvalResult.Value(10L))
        expect(reg.evaluate("math.max", listOf(10, 3))).toEqual(DynamoConstantEvalResult.Value(10))
        expect(reg.evaluate("math.max", listOf(10, 3.5))).toEqual(DynamoConstantEvalResult.Value(10.0))
        expect(reg.evaluate("math.pow", listOf(2.0, "bad"))).toEqual(DynamoConstantEvalResult.Leave)

        // str.* / utf8.* wrong arg counts, wrong types, out-of-range indices
        expect(reg.evaluate("str.length", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.toLowerCase", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.toLowerCase", listOf(123))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.toUpperCase", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.toUpperCase", listOf(123))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.trim", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.trim", listOf(123))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.contains", listOf("a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.contains", listOf(1, "a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.contains", listOf("a", 1))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.startsWith", listOf("a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.startsWith", listOf(1, "a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.startsWith", listOf("a", 1))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.endsWith", listOf("a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.endsWith", listOf(1, "a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.endsWith", listOf("a", 1))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.indexOf", listOf("a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.indexOf", listOf(1, "a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.indexOf", listOf("a", 1))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.substring", listOf("a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.substring", listOf(1, 0))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.substring", listOf("ab", "x"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.substring", listOf("ab", -1))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.substring", listOf("ab", 0, "y"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.substring", listOf("ab", 1, 0))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.concat", listOf("x", 1, 2L, 3.5, true))).toEqual(DynamoConstantEvalResult.Value("x123.5true"))
        expect(reg.evaluate("str.charCodeAt", listOf("a"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.charCodeAt", listOf(1, 0))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.charCodeAt", listOf("a", "x"))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("str.charCodeAt", listOf("a", 5))).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("utf8.encode", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("utf8.decode", emptyList())).toEqual(DynamoConstantEvalResult.Leave)
        expect(reg.evaluate("bytes.length", emptyList())).toEqual(DynamoConstantEvalResult.Leave)

        // 2. Test DynamoOptimizationPassContext interning + queries across all 7 phases on O0, O1, O2, O3
        val rawBytes = byteArrayOf(1, 2, 3)

        val phaseRuns = LinkedHashMap<DynamoOptimizationPhase, Int>()
        var contextChecked = false

        fun makeMutatingPhasePass(phase: DynamoOptimizationPhase, onlyOnce: Boolean = true): DynamoIrOptimizationPass =
            object : DynamoIrOptimizationPass {
                override val id = "mut_${phase.name}"
                override val phase = phase
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    val count = (phaseRuns[phase] ?: 0) + 1
                    phaseRuns[phase] = count
                    if (!contextChecked && module.functions.isNotEmpty()) {
                        val fn = module.functions.first()
                        context.hasConstant(fn.id, 0)
                        context.constantOf(fn.id, 0)
                        context.typeOf(fn.id, 0)
                        context.effectsOf(fn.id)
                        context.loopDepthOf(fn.id, 0)

                        val (fnArt1, idxArt1) = context.internPrecompiledArtifact(fn, art)
                        val (fnArt2, idxArt2) = context.internPrecompiledArtifact(fnArt1, art)
                        expect(idxArt1).toBe(idxArt2)
                        expect(fnArt2).toBe(fnArt1)

                        val (modArt1, mIdxArt1) = context.internPrecompiledArtifact(module, art)
                        val (modArt2, mIdxArt2) = context.internPrecompiledArtifact(modArt1, art)
                        expect(mIdxArt1).toBe(mIdxArt2)
                        expect(modArt2).toBe(modArt1)

                        val (fnRx1, idxRx1) = context.internRegex(fn, rx)
                        val (fnRx2, idxRx2) = context.internRegex(fnRx1, rx)
                        expect(idxRx1).toBe(idxRx2)
                        expect(fnRx2).toBe(fnRx1)

                        val (modRx1, mIdxRx1) = context.internRegex(module, rx)
                        val (modRx2, mIdxRx2) = context.internRegex(modRx1, rx)
                        expect(mIdxRx1).toBe(mIdxRx2)
                        expect(modRx2).toBe(modRx1)

                        val (fnFmt1, idxFmt1) = context.internFormatTemplate(fn, fmt)
                        val (fnFmt2, idxFmt2) = context.internFormatTemplate(fnFmt1, fmt)
                        expect(idxFmt1).toBe(idxFmt2)
                        expect(fnFmt2).toBe(fnFmt1)

                        val (modFmt1, mIdxFmt1) = context.internFormatTemplate(module, fmt)
                        val (modFmt2, mIdxFmt2) = context.internFormatTemplate(modFmt1, fmt)
                        expect(mIdxFmt1).toBe(mIdxFmt2)
                        expect(modFmt2).toBe(modFmt1)

                        val (fnB1, idxB1) = context.internBytes(fn, rawBytes)
                        val (fnB2, idxB2) = context.internBytes(fnB1, rawBytes)
                        expect(idxB1).toBe(idxB2)
                        expect(fnB2).toBe(fnB1)

                        val (modB1, mIdxB1) = context.internBytes(module, rawBytes)
                        val (modB2, mIdxB2) = context.internBytes(modB1, rawBytes)
                        expect(mIdxB1).toBe(mIdxB2)
                        expect(modB2).toBe(modB1)

                        val (fnLoad, loadInstr) = context.buildLoadPrecompiledObject(fn, 0, art)
                        expect(loadInstr.opcode).toBe(DynamoOpcode.LOAD_PRECOMPILED_OBJECT)
                        expect(fnLoad.constantPool.precompiledArtifacts.size).toBe(1)
                        contextChecked = true
                    }
                    if (onlyOnce && count > 1) return module
                    return module.copy(metadata = module.metadata + ("phase_${phase.name}_$count" to "1"))
                }
            }

        val sampleFn = DynamoIrBuilder("pipe_fn", returnType = DynamoType.I64).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            constI64(rA, 2L)
            constI64(rB, 3L)
            addI64(rA, rA, rB)
            ret(rA)
        }.build()
        val sampleDeadFn = DynamoIrBuilder("pipe_dead", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 99L)
            ret(r)
        }.build()
        // Include tail-recursive function to hit TCO inside O2/O3 pipeline!
        val tcoSampleFn = DynamoIrBuilder("pipe_tco", params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("acc", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rAcc = allocReg(DynamoType.I64)
            val rZ = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rC = allocReg(DynamoType.Bool)
            val rNext = allocReg(DynamoType.I64)
            val rNextAcc = allocReg(DynamoType.I64)
            val rCall = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bBase = createBlock("base")
            val bRec = createBlock("rec")
            switchToBlock(bEntry)
            loadParam(rN, 0)
            loadParam(rAcc, 1)
            constI64(rZ, 0L)
            cmpI64(rC, rN, rZ, DynamoCmpPredicate.LE)
            branchIfTrue(rC, bBase, bRec)
            switchToBlock(bBase)
            ret(rAcc)
            switchToBlock(bRec)
            constI64(rOne, 1L)
            subI64(rNext, rN, rOne)
            addI64(rNextAcc, rAcc, rOne)
            callDirect(rCall, "pipe_tco", intArrayOf(rNext, rNextAcc))
            ret(rCall)
        }.build()

        val allPasses = DynamoOptimizationPhase.entries.map { makeMutatingPhasePass(it, onlyOnce = true) }

        // O0 with custom passes
        val o0Pipe = DynamoOptimizationPipeline(DynamoOptimizationLevel.O0, reg, allPasses)
        val o0Mod = o0Pipe.optimizeModule(DynamoModule("m_o0", functions = listOf(sampleFn), exports = listOf("pipe_fn")))
        expect(o0Mod.metadata.containsKey("phase_PRE_SIMPLIFY_1")).toBe(true)
        expect(o0Pipe.lastStats.roundsExecuted).toBe(1)

        // O1 multi-round (CFG + precomp + DCE + PRE_SIMPLIFY + POST_IPSCCP + FINAL_CLEANUP)
        phaseRuns.clear()
        val o1JumpSimplifiable = DynamoIrBuilder("o1_fn", returnType = DynamoType.I64).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            switchToBlock(b0)
            constI64(rA, 1L)
            jump(b1)
            switchToBlock(b1)
            constI64(rB, 2L)
            addI64(rA, rA, rB)
            ret(rA)
        }.build()
        val o1Pipe = DynamoOptimizationPipeline(DynamoOptimizationLevel.O1, reg, allPasses)
        val o1Mod = o1Pipe.optimizeModule(DynamoModule("m_o1", functions = listOf(o1JumpSimplifiable, sampleDeadFn), exports = listOf("o1_fn")))
        expect(o1Pipe.lastStats.blocksSimplified > 0).toBe(true)
        expect(o1Pipe.lastStats.constantsPrecomputed > 0).toBe(true)
        expect(o1Pipe.lastStats.functionsPruned).toBe(0)
        expect(o1Mod.metadata.containsKey("phase_POST_IPSCCP_1")).toBe(true)
        expect(o1Mod.metadata.containsKey("phase_FINAL_CLEANUP_1")).toBe(true)

        // O2 & O3 with all 7 phases modifying module + maxRoundsOverride
        phaseRuns.clear()
        val o2Pipe = DynamoOptimizationPipeline(DynamoOptimizationLevel.O2, reg, allPasses, maxRoundsOverride = 2)
        val o2Mod = o2Pipe.optimizeModule(DynamoModule("m_o2", functions = listOf(sampleFn, tcoSampleFn), exports = listOf("pipe_fn", "pipe_tco")))
        expect(o2Pipe.lastStats.tailCallsEliminated > 0).toBe(true)
        for (p in DynamoOptimizationPhase.entries) {
            expect(o2Mod.metadata.containsKey("phase_${p.name}_1")).toBe(true)
        }

        // optimizeFunction edge cases: empty blocks, O0 no passes, O0 with passes, non-exported rename/DCE
        val o2EmptyFn = DynamoFunctionDecl("empty_opt", "empty_opt", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        expect(o2Pipe.optimizeFunction(o2EmptyFn)).toBe(o2EmptyFn)
        expect(DynamoOptimizationPipeline(DynamoOptimizationLevel.O0).optimizeFunction(sampleFn)).toBe(sampleFn)
        val o0OptFn = DynamoOptimizationPipeline(DynamoOptimizationLevel.O0, reg, allPasses).optimizeFunction(sampleFn)
        expect(o0OptFn.id).toBe("pipe_fn")

        // 3. DynamoConstantPoolSession pre-populated dedup & helper methods
        val prePool = DynamoConstantPool(
            ints = longArrayOf(10L),
            doubles = doubleArrayOf(2.5),
            strings = arrayOf("hi"),
            symbols = arrayOf("sym"),
            byteBlobs = arrayOf(byteArrayOf(7, 8)),
            regexDescriptors = arrayOf(rx),
            formatTemplates = arrayOf(fmt),
            precompiledArtifacts = arrayOf(art)
        )
        val sess = DynamoConstantPoolSession(prePool)
        expect(sess.internInt(10L)).toBe(0)
        expect(sess.internDouble(2.5)).toBe(0)
        expect(sess.internString("hi")).toBe(0)
        expect(sess.internSymbol("sym")).toBe(0)
        expect(sess.internBytes(byteArrayOf(7, 8))).toBe(0)
        expect(sess.internRegex(rx)).toBe(0)
        expect(sess.internFormatTemplate(fmt)).toBe(0)
        expect(sess.internPrecompiledArtifact(art)).toBe(0)
        expect(sess.getPrecompiledArtifactOrNull(0)).toEqual(art)
        expect(sess.constI32(0, 5).opcode).toBe(DynamoOpcode.CONST_I32)
        expect(sess.constI64(0, 10L).opcode).toBe(DynamoOpcode.CONST_I64)
        expect(sess.constF64(0, 2.5).opcode).toBe(DynamoOpcode.CONST_F64)
        expect(sess.constBool(0, true).opcode).toBe(DynamoOpcode.CONST_BOOL)
        expect(sess.constStr(0, "hi").opcode).toBe(DynamoOpcode.CONST_STR)
        expect(sess.constNull(0).opcode).toBe(DynamoOpcode.CONST_NULL)
        expect(sess.constBytes(0, byteArrayOf(7, 8)).opcode).toBe(DynamoOpcode.CONST_BYTES)

        // 4. FunctionAnalysisCache invalidate & clear & registerCount resize
        val cache = FunctionAnalysisCache()
        val f1 = DynamoIrBuilder("fac_1", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        cache.defUse(f1)
        val f1Expanded = f1.copy(registerCount = 2, registerTypes = f1.registerTypes + DynamoType.I64)
        cache.defUse(f1Expanded)
        cache.invalidate("fac_1")
        cache.clear()
    }

    it("exercisesConstantPrecomputerCtfeAllOpcodesAndLocalIdentities") {
        val reg = DynamoPureIntrinsicRegistry.DEFAULT
        val pass = DynamoConstantPrecomputerPass(reg)

        // Pure CTFE callee exercising CONST_BYTES, I64/F64 arithmetic, bitwise, shift, cmp, conv, BOX/UNBOX, STR_CONCAT_N, DYN_CONCAT, SWITCH, BRANCH, nested CALL_DIRECT, RETURN_VOID
        val leafHelper = DynamoIrBuilder("ctfe_leaf", params = listOf(DynamoParamDecl("v", DynamoType.I64)), returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rV = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            loadParam(rV, 0)
            constI64(rOne, 1L)
            addI64(rV, rV, rOne)
            ret(rV)
        }.build()

        val voidHelper = DynamoIrBuilder("ctfe_void", returnType = DynamoType.Void).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            retVoid()
        }.build()

        val heavyPureCallee = DynamoIrBuilder("ctfe_heavy", params = listOf(DynamoParamDecl("a", DynamoType.I64)), returnType = DynamoType.Str).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rC = allocReg(DynamoType.I64)
            val rI32 = allocReg(DynamoType.I32)
            val rFA = allocReg(DynamoType.F64)
            val rFB = allocReg(DynamoType.F64)
            val rCond = allocReg(DynamoType.Bool)
            val rBytes = allocReg(DynamoType.Dynamic)
            val rStr = allocReg(DynamoType.Str)
            val rBox = allocReg(DynamoType.Dynamic)
            val rUnbox = allocReg(DynamoType.I64)
            val rIntrinsic = allocReg(DynamoType.I64)
            val rSub = allocReg(DynamoType.I64)
            val rVoid = allocReg(DynamoType.Dynamic)

            val bEntry = createBlock("entry")
            val bSw1 = createBlock("sw1")
            val bSwDef = createBlock("sw_def")
            val bDone = createBlock("done")

            switchToBlock(bEntry)
            nop()
            loadParam(rA, 0)
            constI32(rI32, 3)
            constI64(rB, 4L)
            constBytes(rBytes, byteArrayOf(1, 2))
            constNull(rBox)
            constBool(rCond, true)
            move(rC, rA)
            addI64(rC, rC, rB)
            subI64(rC, rC, rB)
            mulI64(rC, rC, rB)
            divI64(rC, rC, rB)
            remI64(rC, rC, rB)
            negI64(rC, rC)
            negI64(rC, rC)
            andI64(rC, rC, rB)
            orI64(rC, rC, rB)
            xorI64(rC, rC, rB)
            shlI64(rC, rC, rB)
            shrI64(rC, rC, rB)
            ushrI64(rC, rC, rB)
            cmpI64(rCond, rA, rB, DynamoCmpPredicate.LT)
            convI64ToF64(rFA, rA)
            constF64(rFB, 2.5)
            addF64(rFA, rFA, rFB)
            subF64(rFA, rFA, rFB)
            mulF64(rFA, rFA, rFB)
            divF64(rFA, rFA, rFB)
            remF64(rFA, rFA, rFB)
            negF64(rFA, rFA)
            cmpF64(rCond, rFA, rFB, DynamoCmpPredicate.LE)
            convF64ToI64(rC, rFA)
            convI32ToI64(rC, rI32)
            convI64ToI32(rI32, rC)
            box(rBox, rC, DynamoType.I64)
            unbox(rUnbox, rBox, DynamoType.I64)
            callDirect(rIntrinsic, "math.abs", intArrayOf(rUnbox))
            callDirect(rSub, "ctfe_leaf", intArrayOf(rIntrinsic))
            callDirect(rVoid, "ctfe_void")
            branchIfFalse(rCond, bSwDef, bSw1)

            switchToBlock(bSw1)
            switchTable(rSub, longArrayOf(4L), intArrayOf(bSwDef), bDone)

            switchToBlock(bSwDef)
            constStr(rStr, "ok:")
            dynBinary(DynamoOpcode.DYN_CONCAT, rStr, rStr, rSub)
            strConcatN(rStr, intArrayOf(rStr, rVoid))
            jump(bDone)

            switchToBlock(bDone)
            ret(rStr)
        }.build()

        val caller = DynamoIrBuilder("ctfe_caller", returnType = DynamoType.Str).apply {
            val rArg = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.Str)
            constI64(rArg, 5L)
            callDirect(rOut, "ctfe_heavy", intArrayOf(rArg))
            ret(rOut)
        }.build()

        val callees = mapOf("ctfe_leaf" to leafHelper, "ctfe_void" to voidHelper, "ctfe_heavy" to heavyPureCallee)
        val foldedCaller = pass.run(caller, resolveCallee = { callees[it] })
        expect(foldedCaller.blocks[0].instructions.any { it.opcode == DynamoOpcode.CONST_STR }).toBe(true)

        // Direct CTFE failure cases: div by 0, rem by 0, unsupported opcode
        val divZeroCallee = DynamoIrBuilder("ctfe_div0", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rX = allocReg(DynamoType.I64)
            val rZ = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            constI64(rZ, 0L)
            divI64(rX, rX, rZ)
            ret(rX)
        }.build()
        val callerDiv0 = DynamoIrBuilder("c_div0", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            callDirect(r, "ctfe_div0", intArrayOf(r))
            ret(r)
        }.build()
        val afterDiv0 = pass.run(callerDiv0, resolveCallee = { if (it == "ctfe_div0") divZeroCallee else null })
        expect(afterDiv0.blocks[0].instructions.any { it.opcode == DynamoOpcode.CALL_DIRECT }).toBe(true)

        // Local algebraic identities, MOVE self-copy -> NOP, MOVE const materialization,
        // STR_CONCAT_N coarsening to MOVE, DYN_CONCAT reassociation, SWITCH_TABLE fold, narrow dstTypes
        val localIdentities = DynamoIrBuilder("local_ident", params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("fx", DynamoType.F64), DynamoParamDecl("s", DynamoType.Str)), returnType = DynamoType.I64).apply {
            val rX = allocReg(DynamoType.I64)
            val rFx = allocReg(DynamoType.F64)
            val rS = allocReg(DynamoType.Str)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rNegOne = allocReg(DynamoType.I64)
            val rFOne = allocReg(DynamoType.F64)
            val rTwo = allocReg(DynamoType.I64)
            val rF2 = allocReg(DynamoType.F64)
            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rI32 = allocReg(DynamoType.I32)
            val rF32 = allocReg(DynamoType.F32)
            val rBool = allocReg(DynamoType.Bool)
            val rCopy = allocReg(DynamoType.I64)
            val rStrA = allocReg(DynamoType.Str)
            val rStrB = allocReg(DynamoType.Str)
            val rConcat1 = allocReg(DynamoType.Str)
            val rConcat2 = allocReg(DynamoType.Str)
            val rCoarsen = allocReg(DynamoType.Str)

            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")

            switchToBlock(b0)
            loadParam(rX, 0)
            loadParam(rFx, 1)
            loadParam(rS, 2)
            constI64(rZero, 0L)
            constI64(rOne, 1L)
            constI64(rNegOne, -1L)
            constI64(rTwo, 2L)
            constF64(rFOne, 1.0)
            constF64(rF2, 2.0)

            move(rCopy, rCopy) // self-copy -> NOP
            move(rCopy, rTwo)  // constant materialization
            negI64(rI8, rTwo)
            addI64(rU8, rTwo, rOne)
            subI64(rI16, rTwo, rOne)
            mulI64(rI32, rTwo, rTwo)
            negF64(rF32, rF2)
            convI64ToF64(rF32, rTwo)
            cmpI64(rBool, rTwo, rOne, DynamoCmpPredicate.GT)
            cmpF64(rBool, rF2, rFOne, DynamoCmpPredicate.LE)
            cmpI64(rBool, rTwo, rTwo, DynamoCmpPredicate.EQ)
            cmpI64(rBool, rTwo, rOne, DynamoCmpPredicate.NE)
            cmpI64(rBool, rOne, rTwo, DynamoCmpPredicate.LT)
            cmpI64(rBool, rTwo, rTwo, DynamoCmpPredicate.GE)
            cmpF64(rBool, rF2, rF2, DynamoCmpPredicate.EQ)
            cmpF64(rBool, rF2, rFOne, DynamoCmpPredicate.NE)
            cmpF64(rBool, rF2, rFOne, DynamoCmpPredicate.GT)
            cmpF64(rBool, rF2, rF2, DynamoCmpPredicate.GE)

            // Identities on unknown rX / rFx
            addI64(rCopy, rX, rZero)
            subI64(rCopy, rX, rX)
            mulI64(rCopy, rX, rZero)
            mulI64(rCopy, rX, rOne)
            divI64(rCopy, rX, rOne)
            remI64(rCopy, rX, rOne)
            andI64(rCopy, rX, rZero)
            andI64(rCopy, rX, rNegOne)
            andI64(rCopy, rX, rX)
            orI64(rCopy, rX, rNegOne)
            orI64(rCopy, rX, rZero)
            orI64(rCopy, rX, rX)
            xorI64(rCopy, rX, rZero)
            xorI64(rCopy, rX, rX)
            shlI64(rCopy, rX, rZero)
            shrI64(rCopy, rX, rZero)
            ushrI64(rCopy, rX, rZero)
            mulF64(rF2, rFx, rFOne)
            divF64(rF2, rFx, rFOne)
            remF64(rF32, rF32, rFOne)

            constStr(rStrA, "a")
            constStr(rStrB, "b")
            dynBinary(DynamoOpcode.DYN_CONCAT, rConcat1, rS, rStrA)
            dynBinary(DynamoOpcode.DYN_CONCAT, rConcat2, rConcat1, rStrB) // reassociated to rS + "ab"
            strConcatN(rCoarsen, intArrayOf(rStrA, rStrB)) // folded to constStr "ab"
            // Single non-const + two adjacent consts coarsened to 2 args, and all-const 2 args -> constStr
            val rCoarsen2 = allocReg(DynamoType.Str)
            strConcatN(rCoarsen2, intArrayOf(rS, rStrA, rStrB))

            switchTable(rTwo, longArrayOf(2L), intArrayOf(b1), b2)

            switchToBlock(b1)
            branchIfFalse(rBool, b2, b2)

            switchToBlock(b2)
            ret(rCopy)
        }.build()
        val afterLocal = pass.run(localIdentities)
        expect(afterLocal.blocks[0].instructions.any { it.opcode == DynamoOpcode.NOP }).toBe(true)
        expect(afterLocal.blocks[0].instructions.any { it.opcode == DynamoOpcode.JUMP && it.targetBlock == 1 }).toBe(true)
    }

    it("exercisesIpsccpCfgSimplifierLicmEscapeTcoSpecializerDevirtEffectsDceAndInliner") {
        // 1. IPSCCP: F64Lit/BytesLit join, GUARD_TYPE inline (< 0) & branched, SWITCH_TABLE fold, DYN_CONCAT mixed, intrinsic null/bool/double/float/str/leave
        val ipsccpReg = DynamoPureIntrinsicRegistry.DEFAULT
            .withIntrinsic("test.null") { _, _ -> DynamoConstantEvalResult.Value(null) }
            .withIntrinsic("test.float") { _, _ -> DynamoConstantEvalResult.Value(1.5f) }
            .withIntrinsic("test.bool") { _, _ -> DynamoConstantEvalResult.Value(true) }
            .withIntrinsic("test.leave") { _, _ -> DynamoConstantEvalResult.Leave }
        val ipsccp = DynamoIpsccpPass(ipsccpReg)
        val ipsccpFn = DynamoIrBuilder("ipsccp_all", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.Dynamic).apply {
            val rC = allocReg(DynamoType.Bool)
            val rF1 = allocReg(DynamoType.F64)
            val rF2 = allocReg(DynamoType.F64)
            val rB1 = allocReg(DynamoType.Dynamic)
            val rI64 = allocReg(DynamoType.I64)
            val rI32 = allocReg(DynamoType.I32)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bJoin = createBlock("join")
            val bSw = createBlock("sw")
            val bExit = createBlock("exit")

            switchToBlock(b0)
            loadParam(rC, 0)
            constF64(rF1, 2.5)
            constF64(rF2, 2.5)
            constBytes(rB1, byteArrayOf(9, 8))
            constI64(rI64, 1L)
            constI32(rI32, 1)
            branchIfTrue(rC, b1, b2)

            switchToBlock(b1)
            constF64(rF1, 2.5)
            jump(bJoin)

            switchToBlock(b2)
            constF64(rF1, 2.5)
            jump(bJoin)

            switchToBlock(bJoin)
            negF64(rF2, rF1)
            convI64ToF64(rF2, rI64)
            convF64ToI64(rI64, rF2)
            convI32ToI64(rI64, rI32)
            convI64ToI32(rI32, rI64)
            cmpI64(rBool, rI64, rI64, DynamoCmpPredicate.EQ)
            cmpF64(rBool, rF1, rF2, DynamoCmpPredicate.GT)
            cmpF64(rBool, rF1, rF1, DynamoCmpPredicate.LE)
            dynBinary(DynamoOpcode.DYN_CONCAT, rStr, rF1, rI64)
            callDirect(rOut, "test.null")
            callDirect(rOut, "test.float")
            callDirect(rOut, "test.bool")
            callDirect(rOut, "test.leave")
            // Inline GUARD_TYPE (targetBlock = -1, falseBlock = -1) with matching constant
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rOut, srcA = rF1, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.F64))
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rI64, srcA = rI64, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.I64))
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rOut, srcA = rF1, targetBlock = bSw, falseBlock = bExit, typeArg = DynamoType.Nullable(DynamoType.F64)))

            switchToBlock(bSw)
            switchTable(rI64, longArrayOf(1L), intArrayOf(bExit), bExit)

            switchToBlock(bExit)
            ret(rOut)
        }.build()
        val ipsccpRes = ipsccp.runModuleTracked(DynamoModule("ipsccp_mod", functions = listOf(ipsccpFn), exports = listOf("ipsccp_all")))
        expect(ipsccpRes.constantsPrecomputed > 0).toBe(true)
        expect(ipsccp.runModule(DynamoModule("empty_ipsccp")).functions.size).toBe(0)

        // 2. CFG Simplifier: threadEmptyJumpTrampolines for BRANCH_IF_TRUE (t == f fold + distinct), BRANCH_IF_FALSE, GUARD_TYPE, SWITCH_TABLE (all-same fold + distinct)
        val cfgSimplifier = DynamoCfgSimplifierPass()
        val cfgTrampolines = DynamoIrBuilder("cfg_tramp", params = listOf(DynamoParamDecl("c", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rG = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val bT1 = createBlock("t1")
            val bT2 = createBlock("t2")
            val bBrF = createBlock("brf")
            val bGuard = createBlock("grd")
            val bSw = createBlock("sw")
            val bDestA = createBlock("destA")
            val bDestB = createBlock("destB")

            switchToBlock(b0)
            loadParam(rC, 0)
            loadParam(rK, 1)
            branchIfTrue(rC, bT1, bT2) // both bT1 and bT2 jump to bBrF -> folds to JUMP bBrF!

            switchToBlock(bT1)
            nop()
            jump(bBrF)

            switchToBlock(bT2)
            jump(bBrF)

            switchToBlock(bBrF)
            branchIfFalse(rC, bGuard, bSw)

            switchToBlock(bGuard)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rG, srcA = rK, targetBlock = bT1, falseBlock = bDestA, typeArg = DynamoType.I64)) // bT1 threads to bBrF

            switchToBlock(bSw)
            switchTable(rK, longArrayOf(1L), intArrayOf(bDestA), bDestB)

            switchToBlock(bDestA)
            nop()
            ret(rK)

            switchToBlock(bDestB)
            constI64(rG, 9L)
            ret(rG)
        }.build()
        val cfgOut = cfgSimplifier.run(cfgTrampolines)
        expect(cfgOut.blocks.size < cfgTrampolines.blocks.size).toBe(true)

        // GUARD_TYPE fold with dst == srcA -> JUMP directly
        val guardSameReg = DynamoIrBuilder("grd_same", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rX = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            switchToBlock(b0)
            loadParam(rX, 0)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rX, srcA = rX, targetBlock = b1, falseBlock = b1, typeArg = DynamoType.I64))
            switchToBlock(b1)
            ret(rX)
        }.build()
        val guardFolded = cfgSimplifier.run(guardSameReg)
        expect(guardFolded.blocks.size).toBe(1)

        // 3. LICM: dedicated preheader creation with BRANCH_IF_TRUE/SWITCH_TABLE redirectTarget, symbolIndex=-1 clobber, pure CALL_DIRECT hoist, DIV_I64/LOAD_ENV/GET_STATIC/GET_FIELD hoist
        val pureLicmCallee = DynamoIrBuilder("licm_pure", params = listOf(DynamoParamDecl("a", DynamoType.I64)), returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rA = allocReg(DynamoType.I64)
            loadParam(rA, 0)
            ret(rA)
        }.build()
        val licmFn = DynamoIrBuilder("licm_fn", params = listOf(DynamoParamDecl("c", DynamoType.Bool), DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("obj", DynamoType.Dynamic)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rN = allocReg(DynamoType.I64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rHoistCall = allocReg(DynamoType.I64)
            val rHoistDiv = allocReg(DynamoType.I64)
            val rHoistEnv = allocReg(DynamoType.I64)
            val rHoistStatic = allocReg(DynamoType.I64)
            val rHoistField = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bAlt = createBlock("alt")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            loadParam(rN, 1)
            loadParam(rObj, 2)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            branchIfTrue(rC, bHdr, bAlt) // 2 outside preds -> forces dedicated preheader + redirectTarget!

            switchToBlock(bAlt)
            switchTable(rN, longArrayOf(1L), intArrayOf(bHdr), bHdr)

            switchToBlock(bHdr)
            nop()
            callDirect(rHoistCall, "licm_pure", intArrayOf(rN))
            divI64(rHoistDiv, rN, rOne)
            loadEnv(rHoistEnv, "envA")
            getStatic(rHoistStatic, "Stat.v")
            getField(rHoistField, rObj, "fld")
            addI64(rSum, rHoistCall, rHoistDiv)
            addI64(rI, rI, rOne)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)

            switchToBlock(bBody)
            jump(bHdr)

            switchToBlock(bExit)
            ret(rSum)
        }.build()
        val licmMod = DynamoLicmPass().runModule(DynamoModule("licm_mod", functions = listOf(pureLicmCallee, licmFn), exports = listOf("licm_fn")))
        val optLicmFn = licmMod.functions.first { it.id == "licm_fn" }
        expect(optLicmFn.blocks.any { it.label.startsWith("preheader_") }).toBe(true)

        // Loop with clobbering CALL_VIRTUAL and symbolIndex=-1 SET_FIELD/SET_STATIC/STORE_ENV prevents hoisting memory ops
        val clobberLoopFn = DynamoIrBuilder("licm_clobber", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rVal = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val b0 = createBlock("b0")
            val bLoop = createBlock("loop")
            val bExit = createBlock("exit")
            switchToBlock(b0)
            loadParam(rN, 0)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            jump(bLoop)
            switchToBlock(bLoop)
            emit(DynamoInstruction(DynamoOpcode.SET_FIELD, srcA = rN, srcB = rOne, symbolIndex = -1))
            emit(DynamoInstruction(DynamoOpcode.SET_STATIC, srcA = rOne, symbolIndex = -1))
            emit(DynamoInstruction(DynamoOpcode.STORE_ENV, srcA = rOne, symbolIndex = -1))
            callVirtual(rVal, rN, "tick")
            getField(rVal, rN, "f")
            addI64(rI, rI, rOne)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bLoop, bExit)
            switchToBlock(bExit)
            ret(rVal)
        }.build()
        val afterClobber = DynamoLicmPass().run(clobberLoopFn)
        expect(afterClobber.blocks.size).toBe(3)

        // 4. EscapeAnalysis: dominating write across blocks, __proto__ disqualify, empty array -> NOP, array growth past initLen, cell srcA=-1
        val escapeFn = DynamoIrBuilder("escape_cov", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rObjDom = allocReg(DynamoType.Dynamic)
            val rObjProto = allocReg(DynamoType.Dynamic)
            val rObjUndom = allocReg(DynamoType.Dynamic)
            val rArrEmpty = allocReg(DynamoType.Dynamic)
            val rArrGrow = allocReg(DynamoType.Dynamic)
            val rCellNull = allocReg(DynamoType.Dynamic)
            val rIdx0 = allocReg(DynamoType.I64)
            val rIdx2 = allocReg(DynamoType.I64)
            val rVal = allocReg(DynamoType.I64)
            val rTmp = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")

            switchToBlock(b0)
            loadParam(rC, 0)
            constI64(rIdx0, 0L)
            constI64(rIdx2, 2L)
            constI64(rVal, 7L)
            newObject(rObjDom)
            setField(rObjDom, "x", rVal) // dominating write in b0!
            newObject(rObjProto)
            setField(rObjProto, "__proto__", rVal) // disqualified!
            newObject(rObjUndom) // read without write -> disqualified!
            newArray(rArrEmpty) // empty array -> NOP!
            newArray(rArrGrow, intArrayOf(rVal))
            setIndex(rArrGrow, rIdx2, rVal) // index 2 > initLen 1
            emit(DynamoInstruction(DynamoOpcode.ALLOC_CELL, dst = rCellNull, srcA = -1))
            branchIfTrue(rC, b1, b2)

            switchToBlock(b1)
            getField(rTmp, rObjDom, "x") // read dominated by b0 write!
            getField(rTmp, rObjProto, "__proto__")
            getField(rTmp, rObjUndom, "missing")
            getIndex(rTmp, rArrGrow, rIdx0)
            getIndex(rTmp, rArrGrow, rIdx2)
            loadCell(rTmp, rCellNull)
            jump(b2)

            switchToBlock(b2)
            ret(rVal)
        }.build()
        val escapeMod = DynamoEscapeAnalysisPass().runModule(DynamoModule("esc_mod", functions = listOf(escapeFn, emptyFn)))
        val escOpt = escapeMod.functions.first { it.id == "escape_cov" }
        expect(escOpt.blocks[0].instructions.any { it.opcode == DynamoOpcode.NOP }).toBe(true)

        // 5. TCO: runModule, tryRegion shifting (finallyBlock >= 0), fewer args CONST_NULL padding, more args than params, NOP+MOVE+RETURN, RETURN_VOID
        val tcoFn = DynamoIrBuilder("tco_cov", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rC = allocReg(DynamoType.Bool)
            val rErr = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.I64)
            val rMoved = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bTry = createBlock("try_b")
            val bCatch = createBlock("catch_b")
            val bFin = createBlock("fin_b")
            val bTail = createBlock("tail_b")
            val bVoid = createBlock("void_b")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rOne, 1L)
            cmpI64(rC, rN, rOne, DynamoCmpPredicate.LE)
            branchIfTrue(rC, bTry, bTail)

            switchToBlock(bTry)
            jump(bFin)

            switchToBlock(bCatch)
            catchException(rErr)
            jump(bFin)

            switchToBlock(bFin)
            ret(rN)

            switchToBlock(bTail)
            subI64(rN, rN, rOne)
            // More args than params (2 args for 1 param) + NOP + MOVE + RETURN
            callDirect(rRes, "tco_cov", intArrayOf(rN, rOne))
            nop()
            move(rMoved, rRes)
            ret(rMoved)

            switchToBlock(bVoid)
            emit(DynamoInstruction(DynamoOpcode.CALL_DIRECT, dst = -1, symbolIndex = addSymbol("tco_cov"), argRegs = intArrayOf()))
            retVoid()

            addTryRegion(bTry, bTry, catchBlock = bCatch, finallyBlock = bFin, catchReg = rErr)
        }.build()
        val tcoMod = DynamoTailCallOptimizerPass().runModule(DynamoModule("tco_mod", functions = listOf(tcoFn)))
        val tcoOpt = tcoMod.functions.first()
        expect(tcoOpt.tryRegions[0].finallyBlock).toBe(4)

        // 6. TypeSpecializer: direct run(), empty fn, tryRegion catchReg, GUARD_TYPE -> MOVE & NOP, DYN_EQ on F64, class constructors & superClass
        val baseCls = DynamoClassDecl(
            name = "Base",
            fields = listOf(DynamoFieldDecl("bf", DynamoType.I64, modifiers = setOf(DynamoModifier.FINAL)))
        )
        val subCls = DynamoClassDecl(
            name = "Sub",
            superClass = "Base",
            modifiers = setOf(DynamoModifier.FINAL),
            fields = listOf(DynamoFieldDecl("sf", DynamoType.I64, visibility = DynamoVisibility.PRIVATE)),
            constructors = listOf(DynamoConstructorDecl(function = DynamoIrBuilder("Sub.<init>", returnType = DynamoType.Void).apply { retVoid() }.build())),
            methods = listOf(DynamoMethodDecl(name = "m", function = emptyFn))
        )
        val specPass = DynamoTypeSpecializerPass()
        expect(specPass.run(emptyFn)).toBe(emptyFn)
        val specFn = DynamoIrBuilder("spec_cov", params = listOf(DynamoParamDecl("f", DynamoType.F64)), returnType = DynamoType.Bool).apply {
            val rF = allocReg(DynamoType.F64)
            val rMoved = allocReg(DynamoType.Dynamic)
            val rEq = allocReg(DynamoType.Dynamic)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val bC = createBlock("c")
            switchToBlock(b0)
            loadParam(rF, 0)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rF, srcA = rF, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.F64))
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rMoved, srcA = rF, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.F64))
            dynBinary(DynamoOpcode.DYN_EQ, rEq, rF, rMoved)
            ret(rEq)
            switchToBlock(bC)
            catchException(rErr)
            ret(rEq)
            addTryRegion(b0, b0, catchBlock = bC, catchReg = rErr)
        }.build()
        val specMod = specPass.runModule(DynamoModule("spec_m", classes = listOf(baseCls, subCls), functions = listOf(specFn)))
        expect(specMod.functions.first().blocks[0].instructions.any { it.opcode == DynamoOpcode.CMP_F64 }).toBe(true)

        // 7. Devirtualizer: superClass field, concrete > 1 with PRIVATE/FINAL field, FINAL class missing field without/with 0-arg method, MOVE type prop
        val openBase = DynamoClassDecl(
            name = "OpenBase",
            fields = listOf(DynamoFieldDecl("privF", DynamoType.I64, visibility = DynamoVisibility.PRIVATE))
        )
        val childA = DynamoClassDecl(name = "ChildA", superClass = "OpenBase")
        val childB = DynamoClassDecl(name = "ChildB", superClass = "OpenBase")
        val devirtCaller = DynamoIrBuilder("devirt_cov", params = listOf(DynamoParamDecl("b", DynamoType.Ref("OpenBase")), DynamoParamDecl("s", DynamoType.Ref("Sub"))), returnType = DynamoType.I64).apply {
            val rB = allocReg(DynamoType.Ref("OpenBase"))
            val rS = allocReg(DynamoType.Ref("Sub"))
            val rS2 = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I64)
            loadParam(rB, 0)
            loadParam(rS, 1)
            move(rS2, rS) // local MOVE propagates Ref("Sub")
            emit(DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = rOut, srcA = rB, icSlot = allocIcSlot("privF"), symbolIndex = addSymbol("privF")))
            emit(DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = rOut, srcA = rS2, icSlot = allocIcSlot("bf"), symbolIndex = addSymbol("bf")))
            emit(DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = rOut, srcA = rS2, icSlot = allocIcSlot("unknownProp"), symbolIndex = addSymbol("unknownProp")))
            emit(DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = rOut, srcA = rS2, icSlot = allocIcSlot("m"), symbolIndex = addSymbol("m")))
            ret(rOut)
        }.build()
        val devirtMod = DynamoDevirtualizerPass().runModule(DynamoModule("dev_m", classes = listOf(openBase, childA, childB, baseCls, subCls), functions = listOf(devirtCaller, emptyFn)))
        val getFieldCount = devirtMod.functions.first { it.id == "devirt_cov" }.blocks[0].instructions.count { it.opcode == DynamoOpcode.GET_FIELD }
        expect(getFieldCount).toBe(3)

        // 8. EffectAnalyzer: empty module, DYN_CAST(Str), escaping LOAD_CELL/STORE_CELL, STORE_CELL srcB escaping, tail recursion with NOP+MOVE+RETURN / RETURN_VOID
        val effAnalyzer = DynamoEffectAnalyzer()
        expect(effAnalyzer.analyzeModule(DynamoModule("eff_empty")).functions.size).toBe(0)
        val effFn = DynamoIrBuilder("eff_cov", params = listOf(DynamoParamDecl("p", DynamoType.Dynamic)), returnType = DynamoType.Void).apply {
            val rP = allocReg(DynamoType.Dynamic)
            val rC1 = allocReg(DynamoType.Dynamic)
            val rC2 = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Str)
            loadParam(rP, 0)
            dynCast(rOut, rP, DynamoType.Str)
            allocCell(rC1, rP)
            allocCell(rC2, rP)
            storeCell(rC2, rC1) // rC1 stored into rC2 escapes rC1!
            loadCell(rP, rP)     // non-local cell -> localPure=false, localNoThrow=false
            storeCell(rP, rP)    // non-local cell -> mutates globals
            emit(DynamoInstruction(DynamoOpcode.CALL_DIRECT, dst = -1, symbolIndex = addSymbol("eff_cov")))
            retVoid()
        }.build()
        val effRes = effAnalyzer.analyzeModule(DynamoModule("eff_m", functions = listOf(effFn)))
        expect(effRes.functions[0].effects.isTailRecursive).toBe(true)
        expect(effRes.functions[0].effects.isNoThrow).toBe(false)

        // 9. ModuleDcePass: compactRegisters=false / compactConstantPool=false, intermediate NOP removal, dead ALLOC_CELL, dead pure CALL_DIRECT, pool compaction
        val pureDeadHelper = DynamoIrBuilder("dce_pure_dead", returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        val dceTarget = DynamoIrBuilder("dce_cov", returnType = DynamoType.I64).apply {
            val rDeadCell = allocReg(DynamoType.Dynamic)
            val rDeadCall = allocReg(DynamoType.I64)
            val rDeadRx = allocReg(DynamoType.Dynamic)
            val rDeadFmt = allocReg(DynamoType.Dynamic)
            val rDeadArt = allocReg(DynamoType.Dynamic)
            val rRet = allocReg(DynamoType.I64)
            nop()
            allocCell(rDeadCell, -1)
            callDirect(rDeadCall, "dce_pure_dead")
            loadPrecompiledRegex(rDeadRx, rx)
            loadFormatTemplate(rDeadFmt, fmt)
            loadPrecompiledObject(rDeadArt, art)
            constI64(rRet, 42L)
            ret(rRet)
        }.build()
        val dceNoCompact = DynamoModuleDcePass(compactRegisters = false, compactConstantPool = false)
            .runModule(DynamoModule("dce_m", functions = listOf(pureDeadHelper, dceTarget, emptyFn), exports = listOf("dce_cov")))
        expect(dceNoCompact.functions.first { it.id == "dce_cov" }.blocks[0].instructions.size).toBe(2)

        // 10. FunctionInlinerPass: inlineIntoCaller, ineligible callees (neverInline, captureNames, LOAD_THIS, too large, empty), fewer args CONST_NULL, GUARD_TYPE & try finally in caller/callee
        val neverInline = DynamoIrBuilder("inl_never", returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isNeverInline = true)
            val r = allocReg(DynamoType.I64); constI64(r, 1L); ret(r)
        }.build()
        val capCallee = DynamoIrBuilder("inl_cap", captureNames = listOf("x"), returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64); constI64(r, 1L); ret(r)
        }.build()
        val thisCallee = DynamoIrBuilder("inl_this", returnType = DynamoType.Dynamic).apply {
            val r = allocReg(DynamoType.Dynamic); loadThis(r); ret(r)
        }.build()
        val guardTryCallee = DynamoIrBuilder("inl_ok", params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.Dynamic)), returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isNoThrow = true)
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.Dynamic)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val bC = createBlock("c")
            val bF = createBlock("f")
            switchToBlock(b0)
            loadParam(rA, 0)
            loadParam(rB, 1)
            guardType(rA, DynamoType.I64, b1, b1)
            switchToBlock(b1)
            ret(rA)
            switchToBlock(bC)
            catchException(rErr)
            jump(bF)
            switchToBlock(bF)
            ret(rA)
            addTryRegion(b0, b0, catchBlock = bC, finallyBlock = bF, catchReg = rErr)
        }.build()
        val inlCaller = DynamoIrBuilder("inl_caller", returnType = DynamoType.I64).apply {
            val rA = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val bC = createBlock("c")
            val bF = createBlock("f")
            switchToBlock(b0)
            constI64(rA, 5L)
            callDirect(rOut, "inl_never")
            callDirect(rOut, "inl_cap")
            callDirect(rOut, "inl_this")
            callDirect(rOut, "empty_opt")
            callDirect(rOut, "inl_ok", intArrayOf(rA)) // omits 2nd param -> CONST_NULL padded!
            ret(rOut)
            switchToBlock(bC)
            catchException(rErr)
            jump(bF)
            switchToBlock(bF)
            ret(rOut)
            addTryRegion(b0, b0, catchBlock = bC, finallyBlock = bF, catchReg = rErr)
        }.build()
        val inlMap = mapOf(
            "inl_never" to neverInline,
            "inl_cap" to capCallee,
            "inl_this" to thisCallee,
            "empty_opt" to emptyFn,
            "inl_ok" to guardTryCallee
        )
        val inlined = DynamoFunctionInlinerPass().inlineIntoCaller(inlCaller, resolveCallee = { inlMap[it] })
        expect(inlined.blocks.size > inlCaller.blocks.size).toBe(true)
    }

    it("exercisesConstantPrecomputerCfgSimplifierAndLicmRemainingPaths") {
        // 1. ConstantPrecomputer: runModuleTracked default arg, DYN_CONCAT(const, const), moveIfCompatible mismatch,
        //    promoteByteSinkStrings (ArrayOf(I32), non-bytes param, missing pool string), CTFE Short/Byte/Boolean/Dynamic/Nullable/Ref/List/Leave
        val preReg = DynamoPureIntrinsicRegistry.DEFAULT
            .withIntrinsic("test.short") { _, _ -> DynamoConstantEvalResult.Value(7.toShort()) }
            .withIntrinsic("test.byte") { _, _ -> DynamoConstantEvalResult.Value(2.toByte()) }
            .withIntrinsic("test.list") { _, _ -> DynamoConstantEvalResult.Value(listOf(1, 2)) }
        val prePass = DynamoConstantPrecomputerPass(preReg)

        val acceptI32Array = DynamoIrBuilder("accept_i32_arr", params = listOf(DynamoParamDecl("a", DynamoType.ArrayOf(DynamoType.I32))), returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        val acceptStr = DynamoIrBuilder("accept_str", params = listOf(DynamoParamDecl("s", DynamoType.Str)), returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 2L)
            ret(r)
        }.build()
        val ctfeScalars = DynamoIrBuilder("ctfe_scalars", returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rShort = allocReg(DynamoType.Dynamic)
            val rByte = allocReg(DynamoType.Dynamic)
            val rBool = allocReg(DynamoType.Bool)
            val rBoolI64 = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rValOut = allocReg(DynamoType.I64)

            callDirect(rShort, "test.short")
            callDirect(rByte, "test.byte")
            addI64(rSum, rShort, rByte) // 7 + 2 = 9
            constBool(rBool, true)
            unbox(rBoolI64, rBool, DynamoType.I64) // asLong(Boolean) -> 1L
            addI64(rSum, rSum, rBoolI64) // 10L
            unbox(rDyn, rSum, DynamoType.Dynamic) // coerceScalar(..., Dynamic)
            unbox(rValOut, rDyn, DynamoType.Nullable(DynamoType.I64)) // Nullable non-null -> 10L
            addI64(rSum, rSum, rValOut) // 20L
            ret(rSum)
        }.build()
        val ctfeLeaveNullableNull = DynamoIrBuilder("ctfe_leave_nullable_null", returnType = DynamoType.Dynamic).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rNull = allocReg(DynamoType.Dynamic)
            val rNullOut = allocReg(DynamoType.Dynamic)
            constNull(rNull)
            unbox(rNullOut, rNull, DynamoType.Nullable(DynamoType.I64)) // Nullable null -> null -> Leave
            ret(rNullOut)
        }.build()
        val ctfeLeaveRef = DynamoIrBuilder("ctfe_leave_ref", returnType = DynamoType.Dynamic).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val r = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.Dynamic)
            constI64(r, 1L)
            unbox(rOut, r, DynamoType.Ref("Box"))
            ret(rOut)
        }.build()
        val ctfeLeaveLong = DynamoIrBuilder("ctfe_leave_long", returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val r = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.I64)
            constStr(r, "bad")
            unbox(rOut, r, DynamoType.I64)
            ret(rOut)
        }.build()
        val ctfeLeaveDouble = DynamoIrBuilder("ctfe_leave_dbl", returnType = DynamoType.F64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val r = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.F64)
            constStr(r, "bad")
            unbox(rOut, r, DynamoType.F64)
            ret(rOut)
        }.build()
        val ctfeLeaveStrBytes = DynamoIrBuilder("ctfe_leave_str", returnType = DynamoType.Str).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val r = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Str)
            constBytes(r, byteArrayOf(1, 2))
            unbox(rOut, r, DynamoType.Str)
            ret(rOut)
        }.build()
        val ctfeLeaveBranchList = DynamoIrBuilder("ctfe_leave_branch", returnType = DynamoType.I64).apply {
            effects = DynamoFunctionEffects(isPure = true, isReadOnly = true, isNoThrow = true)
            val rL = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I64)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            switchToBlock(b0)
            callDirect(rL, "test.list")
            branchIfTrue(rL, b1, b2)
            switchToBlock(b1)
            constI64(rOut, 1L)
            ret(rOut)
            switchToBlock(b2)
            constI64(rOut, 2L)
            ret(rOut)
        }.build()

        val preCaller = DynamoIrBuilder("pre_caller", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rX = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rDestI32 = allocReg(DynamoType.I32)
            val rSa = allocReg(DynamoType.Str)
            val rSb = allocReg(DynamoType.Str)
            val rConcat = allocReg(DynamoType.Str)
            val rArrStr = allocReg(DynamoType.Str)
            val rKeepStr = allocReg(DynamoType.Str)
            val rBadStr = allocReg(DynamoType.Str)
            val rScalarRes = allocReg(DynamoType.I64)
            val rListRes = allocReg(DynamoType.Dynamic)
            val rTmp = allocReg(DynamoType.Dynamic)

            loadParam(rX, 0)
            constI64(rZero, 0L)
            addI64(rDestI32, rX, rZero) // dstType I32 != srcType I64 -> moveIfCompatible returns null
            constStr(rSa, "foo")
            constStr(rSb, "bar")
            dynBinary(DynamoOpcode.DYN_CONCAT, rConcat, rSa, rSb) // folds to CONST_STR "foobar"
            constStr(rArrStr, "arrBytes")
            callDirect(rTmp, "accept_i32_arr", intArrayOf(rArrStr)) // promotes to CONST_BYTES via ArrayOf(I32)
            constStr(rKeepStr, "keepStr")
            callDirect(rTmp, "accept_str", intArrayOf(rKeepStr)) // stays CONST_STR via non-bytes param
            emit(DynamoInstruction(DynamoOpcode.CONST_STR, dst = rBadStr, constIndex = 999))
            callDirect(rTmp, "utf8.decode", intArrayOf(rBadStr)) // missing pool string fallback
            callDirect(rScalarRes, "ctfe_scalars")
            callDirect(rListRes, "test.list") // rawToConstInstr returns null for List
            callDirect(rTmp, "ctfe_leave_ref")
            callDirect(rTmp, "ctfe_leave_long")
            callDirect(rTmp, "ctfe_leave_dbl")
            callDirect(rTmp, "ctfe_leave_str")
            callDirect(rTmp, "ctfe_leave_branch")
            callDirect(rTmp, "ctfe_leave_nullable_null")
            ret(rScalarRes)
        }.build()

        val preModule = DynamoModule(
            "pre_cov_mod",
            functions = listOf(
                acceptI32Array, acceptStr, ctfeScalars, ctfeLeaveNullableNull, ctfeLeaveRef, ctfeLeaveLong,
                ctfeLeaveDouble, ctfeLeaveStrBytes, ctfeLeaveBranchList, preCaller
            ),
            exports = listOf("pre_caller")
        )
        val (preOptMod, preFolded) = prePass.runModuleTracked(preModule)
        expect(preFolded > 0).toBe(true)
        val optCaller = preOptMod.functions.first { it.id == "pre_caller" }
        expect("foobar" in optCaller.constantPool.strings).toBe(true)
        expect(optCaller.blocks[0].instructions.any { it.opcode == DynamoOpcode.CONST_BYTES }).toBe(true)
        expect(optCaller.blocks[0].instructions.any { it.opcode == DynamoOpcode.ADD_I64 }).toBe(true)
        expect(optCaller.constantPool.ints.any { it == 20L }).toBe(true)
        expect(optCaller.blocks[0].instructions.count { it.opcode == DynamoOpcode.CALL_DIRECT } >= 6).toBe(true)

        // 2. CFG Simplifier: BRANCH_IF_TRUE rewrite (t != f), GUARD_TYPE non-trampoline & inline (-1), SWITCH_TABLE rewrite, tryRegions mapping with finally >= 0 and -1
        val cfgSimplifier = DynamoCfgSimplifierPass()
        val cfgExtraFn = DynamoIrBuilder("cfg_extra", params = listOf(DynamoParamDecl("c", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rG = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val bEntry = createBlock("entry")
            val bTramp = createBlock("tramp")
            val bSw = createBlock("sw")
            val bArm1 = createBlock("arm1")
            val bArm2 = createBlock("arm2")
            val bTry = createBlock("try_b")
            val bCatch = createBlock("catch_b")
            val bFin = createBlock("fin_b")
            val bDef = createBlock("def_b")
            val bCatch2 = createBlock("catch_b2")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            loadParam(rK, 1)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rG, srcA = rK, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.I64))
            branchIfTrue(rC, bTramp, bSw)

            switchToBlock(bTramp)
            nop()
            jump(bArm1)

            switchToBlock(bSw)
            switchTable(rK, longArrayOf(1L, 2L), intArrayOf(bTramp, bArm2), bDef)

            switchToBlock(bArm1)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rG, srcA = rK, targetBlock = bTry, falseBlock = bDef, typeArg = DynamoType.I64))

            switchToBlock(bArm2)
            constI64(rG, 2L)
            ret(rG)

            switchToBlock(bTry)
            divI64(rG, rK, rK)
            jump(bFin)

            switchToBlock(bCatch)
            catchException(rErr)
            jump(bFin)

            switchToBlock(bFin)
            ret(rG)

            switchToBlock(bDef)
            divI64(rG, rK, rK)
            ret(rG)

            switchToBlock(bCatch2)
            catchException(rErr)
            ret(rG)

            addTryRegion(bTry, bTry, catchBlock = bCatch, finallyBlock = bFin, catchReg = rErr)
            addTryRegion(bDef, bDef, catchBlock = bCatch2, finallyBlock = -1, catchReg = rErr)
        }.build()
        val cfgExtraOut = cfgSimplifier.run(cfgExtraFn)
        expect(cfgExtraOut.blocks.size < cfgExtraFn.blocks.size).toBe(true)
        expect(cfgExtraOut.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.SWITCH_TABLE } }).toBe(true)

        // 3. LICM: runModuleTracked default arg, loop tryRegion catchReg in body, non-hoistable BOX, GUARD_TYPE & THROW & inline GUARD_TYPE redirectTarget
        val licmPass = DynamoLicmPass()
        val licmComplexFn = DynamoIrBuilder("licm_complex", params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("obj", DynamoType.Dynamic)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rObj = allocReg(DynamoType.Dynamic)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rInvBase = allocReg(DynamoType.I64)
            val rInvAdd = allocReg(DynamoType.I64)
            val rBoxInv = allocReg(DynamoType.Dynamic)
            val rTmp = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rErr = allocReg(DynamoType.Dynamic)
            val bEntry = createBlock("entry")
            val bTryThrow = createBlock("try_throw")
            val bTryCatch = createBlock("try_catch")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bInnerCatch = createBlock("inner_catch")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            loadParam(rObj, 1)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            constI64(rInvBase, 5L)
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rObj, srcA = rObj, targetBlock = bHdr, falseBlock = bTryThrow, typeArg = DynamoType.Dynamic))

            switchToBlock(bTryThrow)
            throwEx(rObj)

            switchToBlock(bTryCatch)
            catchException(rErr)
            ret(rN)

            switchToBlock(bHdr)
            addI64(rInvAdd, rInvBase, rOne) // invariant, hoisted
            box(rBoxInv, rInvAdd, DynamoType.I64) // invariant inputs, hits isSafeToHoist else -> false
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)

            switchToBlock(bBody)
            divI64(rTmp, rN, rOne)
            addI64(rI, rI, rOne)
            jump(bHdr)

            switchToBlock(bInnerCatch)
            catchException(rErr)
            jump(bHdr)

            switchToBlock(bExit)
            ret(rInvAdd)

            addTryRegion(bTryThrow, bTryThrow, catchBlock = bTryCatch, finallyBlock = bHdr, catchReg = rErr)
            addTryRegion(bBody, bBody, catchBlock = bInnerCatch, catchReg = rErr)
        }.build()

        val licmInlineGuardPred = DynamoFunctionDecl(
            id = "licm_inline_guard_pred",
            name = "licm_inline_guard_pred",
            params = listOf(DynamoParamDecl("c", DynamoType.Bool), DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64,
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(
                    DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L),
                    DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 1, immLong = 1L),
                    DynamoInstruction(DynamoOpcode.CONST_I64, dst = 2, immLong = 1L),
                    DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 2, falseBlock = 1)
                )),
                DynamoBasicBlock(1, "try_inline_guard", listOf(
                    DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = 1, srcA = 1, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.I64)
                )),
                DynamoBasicBlock(2, "hdr", listOf(
                    DynamoInstruction(DynamoOpcode.ADD_I64, dst = 3, srcA = 1, srcB = 2),
                    DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 2, falseBlock = 3)
                )),
                DynamoBasicBlock(3, "exit", listOf(
                    DynamoInstruction(DynamoOpcode.RETURN, srcA = 3)
                ))
            ),
            registerCount = 4,
            registerTypes = listOf(DynamoType.Bool, DynamoType.I64, DynamoType.I64, DynamoType.I64),
            tryRegions = listOf(DynamoTryRegion(tryStartBlock = 1, tryEndBlock = 1, catchBlock = 3, finallyBlock = 2))
        )

        val (licmTrackedMod, hoistedCount) = licmPass.runModuleTracked(
            DynamoModule("licm_cov2", functions = listOf(licmComplexFn, licmInlineGuardPred), exports = listOf("licm_complex", "licm_inline_guard_pred"))
        )
        expect(hoistedCount >= 2).toBe(true)
        val licmComplexOut = licmTrackedMod.functions.first { it.id == "licm_complex" }
        val preheader = licmComplexOut.blocks.first { it.label.startsWith("preheader_") }
        expect(preheader.instructions.any { it.opcode == DynamoOpcode.ADD_I64 }).toBe(true)
        expect(licmComplexOut.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.BOX } }).toBe(true)
    }
}
