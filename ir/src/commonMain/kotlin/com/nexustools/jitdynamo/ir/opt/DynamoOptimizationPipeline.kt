package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Full 12-pass optimization pipeline orchestrating CFG simplification, effect analysis,
 * IPSCCP, CTFE constant precomputation, type specialization, devirtualization, inlining,
 * GVN/CSE + strength reduction, LICM, escape analysis, tail-call optimization, module DCE,
 * and pluggable [DynamoIrOptimizationPass] extension phases. Defaults to [DynamoOptimizationLevel.O3].
 */
class DynamoOptimizationPipeline(
    val level: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val maxRoundsOverride: Int? = null
) {
    var lastStats: DynamoOptimizationStats = DynamoOptimizationStats()
        private set

    private val effectAnalyzer = DynamoEffectAnalyzer(intrinsicRegistry)
    private val cfgSimplifier = DynamoCfgSimplifierPass()
    private val ipsccpPass = DynamoIpsccpPass(intrinsicRegistry)
    private val constPrecompPass = DynamoConstantPrecomputerPass(intrinsicRegistry)
    private val typeSpecializerPass = DynamoTypeSpecializerPass()
    private val devirtualizerPass = DynamoDevirtualizerPass()
    private val gvnCsePass = DynamoGvnCsePass()
    private val licmPass = DynamoLicmPass()
    private val escapeAnalysisPass = DynamoEscapeAnalysisPass()
    private val tcoPass = DynamoTailCallOptimizerPass()
    private val dcePass = DynamoModuleDcePass(intrinsicRegistry)

    private val passesByPhase: Map<DynamoOptimizationPhase, List<DynamoIrOptimizationPass>> =
        customPasses
            .sortedWith(compareBy<DynamoIrOptimizationPass>({ it.priority }, { it.id }))
            .groupBy { it.phase }

    fun optimizeModule(module: DynamoModule): DynamoModule {
        if (level == DynamoOptimizationLevel.O0) {
            lastStats = DynamoOptimizationStats()
            return module
        }

        val maxRounds = maxRoundsOverride ?: when (level) {
            DynamoOptimizationLevel.O0 -> 0
            DynamoOptimizationLevel.O1 -> 2
            DynamoOptimizationLevel.O2 -> 4
            DynamoOptimizationLevel.O3 -> 8
        }

        val inlinerPass = when (level) {
            DynamoOptimizationLevel.O3 -> DynamoFunctionInlinerPass(
                maxInlineInstructions = 60,
                maxHotOrSingleInlineInstructions = 140,
                maxInlineDepth = 6,
                maxCallerInstructions = 3000
            )
            else -> DynamoFunctionInlinerPass(
                maxInlineInstructions = 35,
                maxHotOrSingleInlineInstructions = 80,
                maxInlineDepth = 4,
                maxCallerInstructions = 1500
            )
        }

        var current = module
        var rounds = 0
        var blocksSimplified = 0
        var constantsPrecomputed = 0
        var typesSpecialized = 0
        var callsDevirtualized = 0
        var callsInlined = 0
        var gvnEliminated = 0
        var strengthReduced = 0
        var instructionsHoisted = 0
        var allocationsScalarized = 0
        var tailCallsEliminated = 0
        var functionsPruned = 0

        for (round in 0 until maxRounds) {
            rounds++
            val roundStart = current

            current = runCustomPhase(DynamoOptimizationPhase.PRE_SIMPLIFY, current)

            if (level == DynamoOptimizationLevel.O1) {
                val b0 = countBlocks(current)
                current = cfgSimplifier.runModule(current)
                blocksSimplified += (b0 - countBlocks(current)).coerceAtLeast(0)

                current = runCustomPhase(DynamoOptimizationPhase.POST_IPSCCP, current)

                val c0 = countNonConstOps(current)
                current = constPrecompPass.runModule(current)
                constantsPrecomputed += (c0 - countNonConstOps(current)).coerceAtLeast(0)

                val f0 = current.functions.size
                current = dcePass.runModule(current, pruneInternalFunctions = true)
                functionsPruned += (f0 - current.functions.size).coerceAtLeast(0)

                current = runCustomPhase(DynamoOptimizationPhase.FINAL_CLEANUP, current)

                if (current == roundStart) break
                continue
            }

            // 1. Effect analysis
            current = effectAnalyzer.analyzeModule(current)

            // 2. CFG simplification
            val beforeCfgBlocks = countBlocks(current)
            current = cfgSimplifier.runModule(current)
            blocksSimplified += (beforeCfgBlocks - countBlocks(current)).coerceAtLeast(0)

            // 3. IPSCCP
            val beforeIpsccp = countNonConstOps(current)
            val (afterIpsccp, ipsccpKnownConsts) = ipsccpPass.runModuleWithFacts(current)
            current = afterIpsccp
            constantsPrecomputed += (beforeIpsccp - countNonConstOps(current)).coerceAtLeast(0)
            current = runCustomPhase(DynamoOptimizationPhase.POST_IPSCCP, current, cachedConstants = ipsccpKnownConsts)

            // 4. CTFE & Constant precomputation
            val beforePrecomp = countNonConstOps(current)
            current = constPrecompPass.runModule(current)
            constantsPrecomputed += (beforePrecomp - countNonConstOps(current)).coerceAtLeast(0)

            // 5. Type specialization
            val beforeDyn = countOpcode(current, ::isDynSpecializable)
            current = typeSpecializerPass.runModule(current)
            typesSpecialized += (beforeDyn - countOpcode(current, ::isDynSpecializable)).coerceAtLeast(0)
            current = runCustomPhase(DynamoOptimizationPhase.POST_SPECIALIZE, current)

            // 6. Devirtualization
            val beforeVirt = countOpcode(current) {
                it == DynamoOpcode.CALL_VIRTUAL || it == DynamoOpcode.CALL_METHOD_IC ||
                    it == DynamoOpcode.GET_PROP_IC || it == DynamoOpcode.SET_PROP_IC
            }
            current = devirtualizerPass.runModule(current)
            val afterVirt = countOpcode(current) {
                it == DynamoOpcode.CALL_VIRTUAL || it == DynamoOpcode.CALL_METHOD_IC ||
                    it == DynamoOpcode.GET_PROP_IC || it == DynamoOpcode.SET_PROP_IC
            }
            callsDevirtualized += (beforeVirt - afterVirt).coerceAtLeast(0)

            // 7. Function inlining
            current = runCustomPhase(DynamoOptimizationPhase.PRE_INLINE, current)
            val beforeDirect = countOpcode(current) { it == DynamoOpcode.CALL_DIRECT }
            current = inlinerPass.runModule(current)
            callsInlined += (beforeDirect - countOpcode(current) { it == DynamoOpcode.CALL_DIRECT }).coerceAtLeast(0)
            current = runCustomPhase(DynamoOptimizationPhase.POST_INLINE, current)

            // 8. GVN/CSE + strength reduction
            val beforeDivMul = countOpcode(current) {
                it == DynamoOpcode.MUL_I64 || it == DynamoOpcode.DIV_I64 || it == DynamoOpcode.REM_I64
            }
            val beforeMoves = countOpcode(current) { it == DynamoOpcode.MOVE }
            current = gvnCsePass.runModule(current)
            val afterDivMul = countOpcode(current) {
                it == DynamoOpcode.MUL_I64 || it == DynamoOpcode.DIV_I64 || it == DynamoOpcode.REM_I64
            }
            strengthReduced += (beforeDivMul - afterDivMul).coerceAtLeast(0)
            gvnEliminated += (countOpcode(current) { it == DynamoOpcode.MOVE } - beforeMoves).coerceAtLeast(0)

            // 9. LICM
            val beforeNops = countOpcode(current) { it == DynamoOpcode.NOP }
            current = licmPass.runModule(current)
            instructionsHoisted += (countOpcode(current) { it == DynamoOpcode.NOP } - beforeNops).coerceAtLeast(0)
            current = runCustomPhase(DynamoOptimizationPhase.POST_LICM, current)

            // 10. Escape analysis
            val beforeAllocs = countOpcode(current) {
                it == DynamoOpcode.ALLOC_CELL || it == DynamoOpcode.NEW_OBJECT || it == DynamoOpcode.NEW_ARRAY
            }
            current = escapeAnalysisPass.runModule(current)
            allocationsScalarized += (beforeAllocs - countOpcode(current) {
                it == DynamoOpcode.ALLOC_CELL || it == DynamoOpcode.NEW_OBJECT || it == DynamoOpcode.NEW_ARRAY
            }).coerceAtLeast(0)

            // 11. Tail-call optimization
            val beforeTcoCalls = countOpcode(current) { it == DynamoOpcode.CALL_DIRECT }
            current = tcoPass.runModule(current)
            tailCallsEliminated += (beforeTcoCalls - countOpcode(current) { it == DynamoOpcode.CALL_DIRECT }).coerceAtLeast(0)

            // 12. CFG simplification + Enhanced Module DCE
            val bPre = countBlocks(current)
            val fPre = current.functions.size
            current = cfgSimplifier.runModule(current)
            current = dcePass.runModule(current, pruneInternalFunctions = true)
            blocksSimplified += (bPre - countBlocks(current)).coerceAtLeast(0)
            functionsPruned += (fPre - current.functions.size).coerceAtLeast(0)

            current = runCustomPhase(DynamoOptimizationPhase.FINAL_CLEANUP, current)

            if (current == roundStart) break
        }

        if (level != DynamoOptimizationLevel.O1) {
            current = effectAnalyzer.analyzeModule(current)
        }

        lastStats = DynamoOptimizationStats(
            roundsExecuted = rounds,
            blocksSimplified = blocksSimplified,
            constantsPrecomputed = constantsPrecomputed,
            typesSpecialized = typesSpecialized,
            callsDevirtualized = callsDevirtualized,
            callsInlined = callsInlined,
            gvnEliminated = gvnEliminated,
            strengthReduced = strengthReduced,
            instructionsHoisted = instructionsHoisted,
            allocationsScalarized = allocationsScalarized,
            tailCallsEliminated = tailCallsEliminated,
            functionsPruned = functionsPruned
        )
        return current
    }

    fun optimizeFunction(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        if (fn.blocks.isEmpty() || level == DynamoOptimizationLevel.O0) {
            if (level == DynamoOptimizationLevel.O0) lastStats = DynamoOptimizationStats()
            return fn
        }
        val synthetic = DynamoModule(
            name = "__single_fn_${fn.id}",
            functions = listOf(fn),
            exports = listOf(fn.id)
        )
        val optimized = optimizeModule(synthetic)
        return optimized.functions.firstOrNull { it.id == fn.id } ?: optimized.functions.firstOrNull() ?: fn
    }

    private fun runCustomPhase(
        phase: DynamoOptimizationPhase,
        module: DynamoModule,
        cachedConstants: Map<String, Map<Int, Any?>>? = null
    ): DynamoModule {
        val passes = passesByPhase[phase] ?: return module
        var current = module
        var reuseConstants = cachedConstants
        for (pass in passes) {
            val context = buildPassContext(current, reuseConstants)
            val next = pass.optimize(current, context)
            if (next != current) {
                current = next
                reuseConstants = null
            }
        }
        return current
    }

    private fun buildPassContext(
        module: DynamoModule,
        cachedConstants: Map<String, Map<Int, Any?>>?
    ): DynamoOptimizationPassContext {
        val constants = cachedConstants ?: ipsccpPass.collectKnownConstants(module)
        val types: Map<String, Map<Int, DynamoType>> = typeSpecializerPass.collectInferredTypes(module)
        val allFns = module.allFunctions()
        val effects = LinkedHashMap<String, DynamoFunctionEffects>(allFns.size)
        val depths = LinkedHashMap<String, IntArray>(allFns.size)
        for (fn in allFns) {
            effects[fn.id] = fn.effects
            if (fn.blocks.isNotEmpty()) {
                depths[fn.id] = DynamoCfgDomTree(fn).computeLoopNestingDepth(fn)
            }
        }
        return DynamoOptimizationPassContext(
            module = module,
            level = level,
            intrinsics = intrinsicRegistry,
            knownConstants = constants,
            inferredTypes = types,
            functionEffects = effects,
            loopDepths = depths
        )
    }

    private fun countBlocks(module: DynamoModule): Int =
        module.allFunctions().sumOf { it.blocks.size }

    private fun countNonConstOps(module: DynamoModule): Int =
        countOpcode(module) { op ->
            op != DynamoOpcode.CONST_I32 &&
                op != DynamoOpcode.CONST_I64 &&
                op != DynamoOpcode.CONST_F64 &&
                op != DynamoOpcode.CONST_BOOL &&
                op != DynamoOpcode.CONST_STR &&
                op != DynamoOpcode.CONST_NULL &&
                op != DynamoOpcode.CONST_BYTES &&
                op != DynamoOpcode.NOP
        }

    private inline fun countOpcode(module: DynamoModule, predicate: (DynamoOpcode) -> Boolean): Int {
        var count = 0
        for (fn in module.allFunctions()) {
            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    if (predicate(instr.opcode)) count++
                }
            }
        }
        return count
    }

    private fun isDynSpecializable(op: DynamoOpcode): Boolean = when (op) {
        DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL, DynamoOpcode.DYN_DIV,
        DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR, DynamoOpcode.DYN_BIT_XOR,
        DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR, DynamoOpcode.DYN_EQ,
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
        DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
        DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_CAST,
        DynamoOpcode.UNBOX, DynamoOpcode.GUARD_TYPE -> true
        else -> false
    }
}
