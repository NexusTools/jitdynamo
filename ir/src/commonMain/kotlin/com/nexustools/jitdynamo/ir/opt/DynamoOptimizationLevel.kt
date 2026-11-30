package com.nexustools.jitdynamo.ir.opt

/**
 * Optimization level controlling which IR passes and inline thresholds run in [DynamoOptimizationPipeline].
 */
enum class DynamoOptimizationLevel {
    O0,
    O1,
    O2,
    O3
}
