package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoModule

/**
 * Pluggable IR optimization pass executed by [DynamoOptimizationPipeline] at a specific
 * [DynamoOptimizationPhase] ordered by ascending [priority] then [id].
 */
interface DynamoIrOptimizationPass {
    val id: String
    val phase: DynamoOptimizationPhase
    val priority: Int get() = 100
    val requiresAnalysisContext: Boolean get() = true
    fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule
}
