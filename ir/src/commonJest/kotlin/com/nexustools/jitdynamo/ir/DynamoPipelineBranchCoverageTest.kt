package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoPipelineBranchCoverageSuite = jestSuite("DynamoPipelineBranchCoverageTest") {
    it("exercisesAllOptimizationPhasesLevelsPriorityOrderingAndContextInterners") {
        val observedOrder = ArrayList<String>()
        var contextChecked = false

        val passes = listOf(
            object : DynamoIrOptimizationPass {
                override val id: String = "b-late"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
                override val priority: Int = 50
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "a-early"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
                override val priority: Int = 50
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    if (!contextChecked) {
                        contextChecked = true
                        val fn = module.functions.first()
                        val regex = DynamoRegexDescriptor("[0-9]+", "i", DynamoRegexDialect.PCRE)
                        val (fnR1, rIdx1) = context.internRegex(fn, regex)
                        val (fnR2, rIdx2) = context.internRegex(fnR1, regex)
                        expect(fnR2).toBe(fnR1)
                        expect(rIdx2).toBe(rIdx1)

                        val (modR1, mIdx1) = context.internRegex(module, regex)
                        val (modR2, mIdx2) = context.internRegex(modR1, regex)
                        expect(modR2).toBe(modR1)
                        expect(mIdx2).toBe(mIdx1)

                        val art = DynamoPrecompiledArtifactDescriptor("test.kind", "k1")
                        val (fnA1, aIdx1) = context.internPrecompiledArtifact(fnR2, art)
                        val (fnA2, aIdx2) = context.internPrecompiledArtifact(fnA1, art)
                        expect(fnA2).toBe(fnA1)
                        expect(aIdx2).toBe(aIdx1)

                        val (modA1, maIdx1) = context.internPrecompiledArtifact(modR2, art)
                        val (modA2, maIdx2) = context.internPrecompiledArtifact(modA1, art)
                        expect(modA2).toBe(modA1)
                        expect(maIdx2).toBe(maIdx1)

                        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")
                        val (fnF1, fIdx1) = context.internFormatTemplate(fnA2, fmt)
                        val (fnF2, fIdx2) = context.internFormatTemplate(fnF1, fmt)
                        expect(fnF2).toBe(fnF1)
                        expect(fIdx2).toBe(fIdx1)

                        expect(context.effectsOf(fn.id)).toBeNotNull()
                        expect(context.effectsOf("missing_fn")).toBeNull()
                        expect(context.loopDepthOf(fn.id, 0)).toBe(0)
                        expect(context.loopDepthOf("missing_fn", 99)).toBe(0)
                        expect(context.hasConstant("missing_fn", 0)).toBe(false)
                        expect(context.constantOf("missing_fn", 0)).toBeNull()
                        expect(context.typeOf("missing_fn", 0)).toBeNull()
                    }
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "post-ipsccp"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "post-spec"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_SPECIALIZE
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "pre-inline"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_INLINE
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "post-inline"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_INLINE
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "post-licm"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_LICM
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            },
            object : DynamoIrOptimizationPass {
                override val id: String = "final-clean"
                override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.FINAL_CLEANUP
                override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                    observedOrder.add("$phase:$id")
                    return module
                }
            }
        )

        val fn = DynamoIrBuilder(
            id = "sum_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val rX = allocReg(DynamoType.I64)
            val r2 = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            constI64(r2, 2L)
            addI64(rOut, rX, r2)
            ret(rOut)
        }.build().copy(isExported = true)

        val mod = DynamoModule("pipe_cov", functions = listOf(fn), exports = listOf("sum_fn"))

        val o0Empty = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O0)
        expect(o0Empty.optimizeModule(mod)).toBe(mod)
        expect(o0Empty.lastStats.roundsExecuted).toBe(0)

        val o0WithCustom = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O0, customPasses = passes)
        o0WithCustom.optimizeModule(mod)
        expect(o0WithCustom.lastStats.roundsExecuted).toBe(1)
        expect(observedOrder.size).toBe(passes.size)
        expect("PRE_SIMPLIFY:a-early" in observedOrder).toBe(true)
        observedOrder.clear()

        val o1 = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O1, customPasses = passes)
        o1.optimizeModule(mod)
        expect(observedOrder.indexOf("PRE_SIMPLIFY:a-early") < observedOrder.indexOf("PRE_SIMPLIFY:b-late")).toBe(true)
        expect("POST_IPSCCP:post-ipsccp" in observedOrder).toBe(true)
        expect("FINAL_CLEANUP:final-clean" in observedOrder).toBe(true)
        expect("POST_LICM:post-licm" in observedOrder).toBe(false)

        observedOrder.clear()
        val o2 = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O2, customPasses = passes, maxRoundsOverride = 1)
        o2.optimizeModule(mod)
        expect(o2.lastStats.roundsExecuted).toBe(1)
        for (phase in DynamoOptimizationPhase.entries) {
            expect(observedOrder.any { it.startsWith("${phase.name}:") }).toBe(true)
        }

        val emptyFn = DynamoFunctionDecl("empty_fn", "empty_fn", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        expect(o2.optimizeFunction(emptyFn)).toBe(emptyFn)
        expect(o0Empty.optimizeFunction(fn)).toBe(fn)
        val optSingle = DynamoOptimizationPipeline(DynamoOptimizationLevel.O3).optimizeFunction(fn)
        expect(optSingle.id).toBe("sum_fn")
    }
}
