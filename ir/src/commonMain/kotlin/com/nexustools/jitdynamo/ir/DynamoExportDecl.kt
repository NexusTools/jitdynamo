package com.nexustools.jitdynamo.ir

/**
 * Structured module or namespace export binding mapping a local IR symbol to an exported symbol name.
 */
data class DynamoExportDecl(
    val exportedName: String,
    val localSymbolName: String,
    val kind: DynamoExportKind = DynamoExportKind.VALUE,
    val isDefault: Boolean = false
)
