package com.nexustools.jitdynamo.ir.opt

/**
 * Summary counters collected by [DynamoOptimizationPipeline] across a module or function optimization run.
 */
data class DynamoOptimizationStats(
    val roundsExecuted: Int = 0,
    val blocksSimplified: Int = 0,
    val constantsPrecomputed: Int = 0,
    val typesSpecialized: Int = 0,
    val callsDevirtualized: Int = 0,
    val callsInlined: Int = 0,
    val gvnEliminated: Int = 0,
    val strengthReduced: Int = 0,
    val instructionsHoisted: Int = 0,
    val allocationsScalarized: Int = 0,
    val tailCallsEliminated: Int = 0,
    val functionsPruned: Int = 0
)
