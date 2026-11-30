package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DynamoPipelineBranchCoverageTest {
    @Test
    fun exercisesAllOptimizationPhasesLevelsPriorityOrderingAndContextInterners() {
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
                        assertSame(fnR1, fnR2)
                        assertEquals(rIdx1, rIdx2)

                        val (modR1, mIdx1) = context.internRegex(module, regex)
                        val (modR2, mIdx2) = context.internRegex(modR1, regex)
                        assertSame(modR1, modR2)
                        assertEquals(mIdx1, mIdx2)

                        val art = DynamoPrecompiledArtifactDescriptor("test.kind", "k1")
                        val (fnA1, aIdx1) = context.internPrecompiledArtifact(fnR2, art)
                        val (fnA2, aIdx2) = context.internPrecompiledArtifact(fnA1, art)
                        assertSame(fnA1, fnA2)
                        assertEquals(aIdx1, aIdx2)

                        val (modA1, maIdx1) = context.internPrecompiledArtifact(modR2, art)
                        val (modA2, maIdx2) = context.internPrecompiledArtifact(modA1, art)
                        assertSame(modA1, modA2)
                        assertEquals(maIdx1, maIdx2)

                        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")
                        val (fnF1, fIdx1) = context.internFormatTemplate(fnA2, fmt)
                        val (fnF2, fIdx2) = context.internFormatTemplate(fnF1, fmt)
                        assertSame(fnF1, fnF2)
                        assertEquals(fIdx1, fIdx2)

                        assertNotNull(context.effectsOf(fn.id))
                        assertNull(context.effectsOf("missing_fn"))
                        assertEquals(0, context.loopDepthOf(fn.id, 0))
                        assertEquals(0, context.loopDepthOf("missing_fn", 99))
                        assertFalse(context.hasConstant("missing_fn", 0))
                        assertNull(context.constantOf("missing_fn", 0))
                        assertNull(context.typeOf("missing_fn", 0))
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

        // O0 does not run passes
        val o0 = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O0, customPasses = passes)
        assertSame(mod, o0.optimizeModule(mod))
        assertEquals(0, o0.lastStats.roundsExecuted)
        assertTrue(observedOrder.isEmpty())

        // O1 runs PRE_SIMPLIFY, POST_IPSCCP, FINAL_CLEANUP
        val o1 = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O1, customPasses = passes)
        o1.optimizeModule(mod)
        assertTrue(observedOrder.indexOf("PRE_SIMPLIFY:a-early") < observedOrder.indexOf("PRE_SIMPLIFY:b-late"))
        assertTrue("POST_IPSCCP:post-ipsccp" in observedOrder)
        assertTrue("FINAL_CLEANUP:final-clean" in observedOrder)
        assertFalse("POST_LICM:post-licm" in observedOrder)

        // O2 runs all 7 phases
        observedOrder.clear()
        val o2 = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O2, customPasses = passes, maxRoundsOverride = 1)
        o2.optimizeModule(mod)
        assertEquals(1, o2.lastStats.roundsExecuted)
        for (phase in DynamoOptimizationPhase.entries) {
            assertTrue(observedOrder.any { it.startsWith("${phase.name}:") }, "Expected phase $phase to run")
        }

        // optimizeFunction covers empty block & O0 & O3 paths
        val emptyFn = DynamoFunctionDecl("empty_fn", "empty_fn", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        assertSame(emptyFn, o2.optimizeFunction(emptyFn))
        assertSame(fn, o0.optimizeFunction(fn))
        val optSingle = DynamoOptimizationPipeline(DynamoOptimizationLevel.O3).optimizeFunction(fn)
        assertEquals("sum_fn", optSingle.id)
    }
}
