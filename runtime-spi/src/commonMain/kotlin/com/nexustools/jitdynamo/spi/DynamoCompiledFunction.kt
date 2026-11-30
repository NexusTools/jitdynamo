package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl

/**
 * Executable handle for a single [DynamoFunctionDecl] in a specific execution tier.
 */
interface DynamoCompiledFunction {
    val declaration: DynamoFunctionDecl
    val tier: DynamoExecutionTier
    val invocationCount: Long
    val backEdgeCount: Long
    val icSlots: List<DynamoPolymorphicIC>

    fun invoke(args: Array<Any?> = emptyArray(), receiver: Any? = null): Any?
}
