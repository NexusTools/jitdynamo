package com.nexustools.jitdynamo.ir

/**
 * Source location span attached to IR modules, classes, functions, and diagnostics.
 */
data class DynamoSourceSpan(
    val file: String,
    val startLine: Int,
    val startColumn: Int = 1,
    val endLine: Int = startLine,
    val endColumn: Int = startColumn
)
