package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.plugin.DynamoPluginPackage

/**
 * Output of a [UnifiedPluginCompiler] compilation, including diagnostics, the assembled
 * [DynamoPluginPackage], and its encoded `.jdp` bytes when compilation succeeds.
 */
class PluginCompileResult(
    val success: Boolean,
    val diagnostics: List<PluginCompilerDiagnostic>,
    val pluginPackage: DynamoPluginPackage? = null,
    jdpBytes: ByteArray = ByteArray(0)
) {
    val jdpBytes: ByteArray = jdpBytes.copyOf()

    val errors: List<PluginCompilerDiagnostic>
        get() = diagnostics.filter { it.isError }

    val warnings: List<PluginCompilerDiagnostic>
        get() = diagnostics.filter { it.severity.equals(PluginCompilerDiagnostic.SEVERITY_WARNING, ignoreCase = true) }
}
