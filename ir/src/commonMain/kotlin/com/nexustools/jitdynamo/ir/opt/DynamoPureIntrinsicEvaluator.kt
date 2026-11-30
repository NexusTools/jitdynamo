package com.nexustools.jitdynamo.ir.opt

/**
 * Compile-time evaluator hook for pure intrinsic or standard-library functions invoked via `CALL_DIRECT`.
 */
fun interface DynamoPureIntrinsicEvaluator {
    fun evaluate(functionName: String, args: List<Any?>): DynamoConstantEvalResult
}
