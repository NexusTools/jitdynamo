package com.nexustools.jitdynamo.plugin.compiler

/**
 * Diagnostic emitted by a language frontend, SDK validator, optimizer, or bytecode verifier.
 */
data class PluginCompilerDiagnostic(
    val severity: String,
    val code: String,
    val message: String,
    val filePath: String = "",
    val line: Int = 0,
    val column: Int = 0
) {
    init {
        require(severity.isNotBlank()) { "Diagnostic severity must not be blank" }
        require(code.isNotBlank()) { "Diagnostic code must not be blank" }
        require(message.isNotBlank()) { "Diagnostic message must not be blank" }
    }

    val isError: Boolean
        get() = severity.equals(SEVERITY_ERROR, ignoreCase = true)

    companion object {
        const val SEVERITY_INFO = "info"
        const val SEVERITY_WARNING = "warning"
        const val SEVERITY_ERROR = "error"
    }
}
