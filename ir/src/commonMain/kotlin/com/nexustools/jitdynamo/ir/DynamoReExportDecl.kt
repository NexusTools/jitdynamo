package com.nexustools.jitdynamo.ir

/**
 * Re-export directive forwarding symbols from another module.
 */
data class DynamoReExportDecl(
    val fromModule: String,
    val exportedName: String? = null,
    val localName: String? = null,
    val isWildcard: Boolean = false
)
