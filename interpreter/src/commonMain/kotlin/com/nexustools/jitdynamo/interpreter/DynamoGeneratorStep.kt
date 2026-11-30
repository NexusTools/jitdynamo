package com.nexustools.jitdynamo.interpreter

/**
 * Single resumption result returned by [DynamoGenerator.step].
 */
data class DynamoGeneratorStep(
    val value: Any?,
    val done: Boolean
)
