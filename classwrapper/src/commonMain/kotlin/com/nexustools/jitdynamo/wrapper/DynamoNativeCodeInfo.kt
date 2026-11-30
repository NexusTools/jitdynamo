package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.spi.DynamoExecutionTier

/**
 * Introspection snapshot describing native JIT compilation artifacts for a [DynamoClassController].
 */
data class DynamoNativeCodeInfo(
    val available: Boolean,
    val tier: DynamoExecutionTier,
    val functionNames: List<String>,
    val codeSizesByFunction: Map<String, Int>,
    val description: String
)
