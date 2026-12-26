package com.nexustools.jitdynamo.plugin

/**
 * Deterministic resource and execution limits enforced for a sandboxed plugin instance.
 */
data class DynamoPluginResourceLimits(
    val maxLinearMemoryBytes: Int = 4 * 1024 * 1024,
    val maxLoopFuel: Long = 10_000_000L,
    val maxCallDepth: Int = 128,
    val maxExecutionTimeMs: Long = 5_000L
) {
    init {
        require(maxLinearMemoryBytes >= 0) {
            "maxLinearMemoryBytes must be >= 0 (was $maxLinearMemoryBytes)"
        }
        require(maxLoopFuel > 0L) {
            "maxLoopFuel must be > 0 (was $maxLoopFuel)"
        }
        require(maxCallDepth > 0) {
            "maxCallDepth must be > 0 (was $maxCallDepth)"
        }
        require(maxExecutionTimeMs >= 0L) {
            "maxExecutionTimeMs must be >= 0 (was $maxExecutionTimeMs)"
        }
    }
}
