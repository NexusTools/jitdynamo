package com.nexustools.jitdynamo.ir

/**
 * Comparison predicate used by typed integer and floating-point compare instructions.
 */
enum class DynamoCmpPredicate {
    EQ,
    NE,
    LT,
    LE,
    GT,
    GE
}
