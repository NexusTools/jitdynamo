package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoModule

/**
 * Executable handle for a compiled or interpreted [DynamoModule].
 */
interface DynamoCompiledModule : AutoCloseable {
    val declaration: DynamoModule
    val tier: DynamoExecutionTier
    val functions: Map<String, DynamoCompiledFunction>

    fun getFunction(idOrName: String): DynamoCompiledFunction?

    fun invokeFunction(idOrName: String, args: Array<Any?> = emptyArray(), receiver: Any? = null): Any?

    fun executeTopLevelInit(): Any?

    fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? = null

    override fun close() {}
}
