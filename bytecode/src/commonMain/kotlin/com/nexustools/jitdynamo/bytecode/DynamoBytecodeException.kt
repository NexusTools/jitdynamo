package com.nexustools.jitdynamo.bytecode

/**
 * Thrown when `.dynbc` bytecode encoding or decoding encounters malformed, truncated, or limit-exceeding input.
 */
class DynamoBytecodeException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
