package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoModule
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
            if (passesByPhase.isEmpty()) {
                lastStats = DynamoOptimizationStats()
                return module
            }
            val analysisCache = FunctionAnalysisCache()
            var current = module
            for (phase in DynamoOptimizationPhase.entries) {
                current = runCustomPhase(phase, current, analysisCache).first
            }
            lastStats = DynamoOptimizationStats(roundsExecuted = 1)
            return current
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

        val analysisCache = FunctionAnalysisCache()
        val effectSummaryCache = EffectSummaryCache()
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
            var roundChanged = false

            val preSimp = runCustomPhase(DynamoOptimizationPhase.PRE_SIMPLIFY, current, analysisCache)
            if (preSimp.second) {
                current = preSimp.first
                roundChanged = true
            }

            if (level == DynamoOptimizationLevel.O1) {
                val (afterCfg, cfgBlocks) = cfgSimplifier.runModuleTracked(current)
                if (afterCfg !== current) {
                    current = afterCfg
                    roundChanged = true
                }
                blocksSimplified += cfgBlocks

                val postIpsccp = runCustomPhase(DynamoOptimizationPhase.POST_IPSCCP, current, analysisCache)
                if (postIpsccp.second) {
                    current = postIpsccp.first
                    roundChanged = true
                }

                val (afterPrecomp, folded) = constPrecompPass.runModuleTracked(current, analysisCache)
                if (afterPrecomp !== current) {
                    current = afterPrecomp
                    roundChanged = true
                }
                constantsPrecomputed += folded

                val (afterDce, pruned) = dcePass.runModuleTracked(current, pruneInternalFunctions = true, analysisCache = analysisCache)
                if (afterDce !== current) {
                    current = afterDce
                    roundChanged = true
                }
                functionsPruned += pruned

                val finalClean = runCustomPhase(DynamoOptimizationPhase.FINAL_CLEANUP, current, analysisCache)
                if (finalClean.second) {
                    current = finalClean.first
                    roundChanged = true
                }

                if (!roundChanged) break
                continue
            }

            // 1. Effect analysis
            val afterEffects = effectAnalyzer.analyzeModule(current, effectSummaryCache)
            if (afterEffects !== current) {
                current = afterEffects
                roundChanged = true
            }

            // 2. CFG simplification
            val (afterCfg, cfgBlocks) = cfgSimplifier.runModuleTracked(current)
            if (afterCfg !== current) {
                current = afterCfg
                roundChanged = true
            }
            blocksSimplified += cfgBlocks

            // 3. IPSCCP
            val ipsccpRes = ipsccpPass.runModuleTracked(current, analysisCache)
            if (ipsccpRes.module !== current) {
                current = ipsccpRes.module
                roundChanged = true
            }
            constantsPrecomputed += ipsccpRes.constantsPrecomputed
            val postIpsccp = runCustomPhase(
                DynamoOptimizationPhase.POST_IPSCCP,
                current,
                analysisCache,
                cachedConstants = ipsccpRes.knownConstants
            )
            if (postIpsccp.second) {
                current = postIpsccp.first
                roundChanged = true
            }

            // 4. CTFE & Constant precomputation
            val (afterPrecomp, precompFolded) = constPrecompPass.runModuleTracked(current, analysisCache)
            if (afterPrecomp !== current) {
                current = afterPrecomp
                roundChanged = true
            }
            constantsPrecomputed += precompFolded

            // 5. Type specialization
            val (afterSpec, specOps) = typeSpecializerPass.runModuleTracked(current, analysisCache)
            if (afterSpec !== current) {
                current = afterSpec
                roundChanged = true
            }
            typesSpecialized += specOps
            val postSpec = runCustomPhase(DynamoOptimizationPhase.POST_SPECIALIZE, current, analysisCache)
            if (postSpec.second) {
                current = postSpec.first
                roundChanged = true
            }

            // 6. Devirtualization
            val (afterDevirt, devirtOps) = devirtualizerPass.runModuleTracked(current)
            if (afterDevirt !== current) {
                current = afterDevirt
                roundChanged = true
            }
            callsDevirtualized += devirtOps

            // 7. Function inlining
            val preInline = runCustomPhase(DynamoOptimizationPhase.PRE_INLINE, current, analysisCache)
            if (preInline.second) {
                current = preInline.first
                roundChanged = true
            }
            val (afterInline, inlinedOps) = inlinerPass.runModuleTracked(current, analysisCache)
            if (afterInline !== current) {
                current = afterInline
                roundChanged = true
            }
            callsInlined += inlinedOps
            val postInline = runCustomPhase(DynamoOptimizationPhase.POST_INLINE, current, analysisCache)
            if (postInline.second) {
                current = postInline.first
                roundChanged = true
            }

            // 8. GVN/CSE + strength reduction
            val (afterGvn, gvnOps, strengthOps) = gvnCsePass.runModuleTracked(current, analysisCache)
            if (afterGvn !== current) {
                current = afterGvn
                roundChanged = true
            }
            gvnEliminated += gvnOps
            strengthReduced += strengthOps

            // 9. LICM
            val (afterLicm, hoistedOps) = licmPass.runModuleTracked(current, analysisCache)
            if (afterLicm !== current) {
                current = afterLicm
                roundChanged = true
            }
            instructionsHoisted += hoistedOps
            val postLicm = runCustomPhase(DynamoOptimizationPhase.POST_LICM, current, analysisCache)
            if (postLicm.second) {
                current = postLicm.first
                roundChanged = true
            }

            // 10. Escape analysis
            val (afterEscape, scalarizedOps) = escapeAnalysisPass.runModuleTracked(current, analysisCache)
            if (afterEscape !== current) {
                current = afterEscape
                roundChanged = true
            }
            allocationsScalarized += scalarizedOps

            // 11. Tail-call optimization
            val (afterTco, tcoOps) = tcoPass.runModuleTracked(current)
            if (afterTco !== current) {
                current = afterTco
                roundChanged = true
            }
            tailCallsEliminated += tcoOps

            // 12. CFG simplification + Enhanced Module DCE
            val (afterCfg2, cfgBlocks2) = cfgSimplifier.runModuleTracked(current)
            if (afterCfg2 !== current) {
                current = afterCfg2
                roundChanged = true
            }
            blocksSimplified += cfgBlocks2
            val (afterDce, prunedFns) = dcePass.runModuleTracked(current, pruneInternalFunctions = true, analysisCache = analysisCache)
            if (afterDce !== current) {
                current = afterDce
                roundChanged = true
            }
            functionsPruned += prunedFns

            val finalClean = runCustomPhase(DynamoOptimizationPhase.FINAL_CLEANUP, current, analysisCache)
            if (finalClean.second) {
                current = finalClean.first
                roundChanged = true
            }

            if (!roundChanged) break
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

    fun optimizeFunction(fn: DynamoFunctionDecl, optimizeNested: Boolean = true): DynamoFunctionDecl {
        if (fn.blocks.isEmpty() || (level == DynamoOptimizationLevel.O0 && passesByPhase.isEmpty())) {
            if (level == DynamoOptimizationLevel.O0 && passesByPhase.isEmpty()) {
                lastStats = DynamoOptimizationStats()
            }
            return fn
        }
        val stripNested = !optimizeNested && fn.nestedFunctions.isNotEmpty()
        val targetFn = if (stripNested) fn.copy(nestedFunctions = emptyList()) else fn
        val synthetic = DynamoModule(
            name = "__single_fn_${targetFn.id}",
            functions = listOf(targetFn),
            exports = listOf(targetFn.id)
        )
        val optimized = optimizeModule(synthetic)
        val optFn = optimized.functions.firstOrNull { it.id == targetFn.id } ?: optimized.functions.firstOrNull() ?: targetFn
        return if (stripNested) optFn.copy(nestedFunctions = fn.nestedFunctions) else optFn
    }

    private fun runCustomPhase(
        phase: DynamoOptimizationPhase,
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache,
        cachedConstants: Map<String, Map<Int, Any?>>? = null
    ): Pair<DynamoModule, Boolean> {
        val passes = passesByPhase[phase] ?: return module to false
        var current = module
        var reuseConstants = cachedConstants
        var anyChanged = false
        for (pass in passes) {
            val context = if (pass.requiresAnalysisContext) {
                buildPassContext(current, analysisCache, reuseConstants)
            } else {
                DynamoOptimizationPassContext(
                    module = current,
                    level = level,
                    intrinsics = intrinsicRegistry
                )
            }
            val next = pass.optimize(current, context)
            if (next !== current) {
                current = next
                reuseConstants = null
                anyChanged = true
            }
        }
        return current to anyChanged
    }

    private fun buildPassContext(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache,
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
                depths[fn.id] = analysisCache.loopDepths(fn)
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
}
