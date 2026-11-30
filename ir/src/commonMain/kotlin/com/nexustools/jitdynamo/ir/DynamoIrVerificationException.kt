package com.nexustools.jitdynamo.ir

/**
 * Thrown by [DynamoIrVerifier] when a [DynamoModule] or [DynamoFunctionDecl] violates structural IR invariants.
 */
class DynamoIrVerificationException(
    message: String,
    val functionId: String? = null,
    val blockId: Int? = null,
    val instructionIndex: Int? = null
) : IllegalArgumentException(
    buildString {
        if (functionId != null) append("[$functionId")
        if (blockId != null) append(":bb$blockId")
        if (instructionIndex != null) append("@$instructionIndex")
        if (functionId != null) append("] ")
        append(message)
    }
)
