package com.nexustools.jitdynamo.ir.opt

/**
 * Well-defined extension hooks within each round of [DynamoOptimizationPipeline].
 */
enum class DynamoOptimizationPhase {
    PRE_SIMPLIFY,
    POST_IPSCCP,
    PRE_INLINE,
    POST_INLINE,
    POST_SPECIALIZE,
    POST_LICM,
    FINAL_CLEANUP
}
