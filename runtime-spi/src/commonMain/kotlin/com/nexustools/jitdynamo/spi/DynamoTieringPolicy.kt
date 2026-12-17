package com.nexustools.jitdynamo.spi

/**
 * Tiering thresholds and fallback policy governing promotion from Tier 0 interpretation to Tier 1 JIT.
 */
data class DynamoTieringPolicy(
    val invocationThreshold: Int = 32,
    val loopBackEdgeThreshold: Int = 512,
    val allowInterpreterFallback: Boolean = true,
    val forceTier: DynamoExecutionTier? = null,
    val onPromotionFailure: ((functionName: String, cause: Throwable) -> Unit)? = null
)
