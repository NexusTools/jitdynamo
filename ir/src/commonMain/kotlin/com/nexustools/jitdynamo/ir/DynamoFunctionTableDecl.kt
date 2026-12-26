package com.nexustools.jitdynamo.ir

/**
 * Declares an indexed indirect-call function table for `CALL_INDIRECT_TABLE`.
 */
data class DynamoFunctionTableDecl(
    val name: String,
    val functionIds: List<String>
)
