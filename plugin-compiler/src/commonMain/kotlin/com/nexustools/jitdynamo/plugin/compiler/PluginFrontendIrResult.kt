package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.plugin.DynamoPluginEntrypoint

/**
 * Result produced by a [PluginLanguageFrontend] after lowering source code to Dynamo IR.
 */
data class PluginFrontendIrResult(
    val modules: List<DynamoModule>,
    val entrypoints: List<DynamoPluginEntrypoint>,
    val diagnostics: List<PluginCompilerDiagnostic> = emptyList(),
    val discoveredCapabilities: Set<String> = emptySet(),
    val parameterSchemaJson: String = "",
    val contributionJson: String = ""
) {
    val hasErrors: Boolean
        get() = diagnostics.any { it.isError }
}
