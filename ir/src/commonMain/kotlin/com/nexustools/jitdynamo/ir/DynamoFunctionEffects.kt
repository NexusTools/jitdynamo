package com.nexustools.jitdynamo.ir

/**
 * Static effect and optimization-hint flags attached to a [DynamoFunctionDecl].
 */
data class DynamoFunctionEffects(
    val isPure: Boolean = false,
    val isReadOnly: Boolean = false,
    val isNoThrow: Boolean = false,
    val isNoAlloc: Boolean = false,
    val isLeaf: Boolean = false,
    val isTailRecursive: Boolean = false,
    val isInlineCandidate: Boolean = false,
    val isNeverInline: Boolean = false,
    val mayMutateGlobals: Boolean = true,
    val mayEscapeArgs: Boolean = true
)
