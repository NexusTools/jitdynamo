package com.nexustools.jitdynamo.ir

/**
 * Source-level stack frame mapping metadata for diagnostics and stack trace reconstruction.
 */
data class DynamoStackFrameDescriptor(
    val canonicalId: String,
    val originalClassName: String? = null,
    val originalFunctionName: String,
    val originalNamespace: String = "",
    val sourceFile: String = "<unknown>",
    val isStatic: Boolean = false,
    val callKind: String = "function"
)
