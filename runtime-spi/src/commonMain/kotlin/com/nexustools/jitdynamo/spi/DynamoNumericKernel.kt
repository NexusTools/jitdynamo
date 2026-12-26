package com.nexustools.jitdynamo.spi

/**
 * Unboxed direct-invocation handle for a numerical kernel operating on a [DynamoLinearArena].
 */
interface DynamoNumericKernel {
    val name: String

    fun invokeArena(arena: DynamoLinearArena, iArg0: Int = 0, iArg1: Int = 0, fArg0: Double = 0.0): Int
}
