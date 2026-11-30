package com.nexustools.jitdynamo.ir.opt

/**
 * Outcome of compile-time constant evaluation for a pure intrinsic or pure IR function call.
 */
sealed class DynamoConstantEvalResult {
    data class Value(val value: Any?) : DynamoConstantEvalResult()
    data object Leave : DynamoConstantEvalResult()
}
