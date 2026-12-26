package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.plugin.DynamoPluginResourceLimits

/**
 * Input request for compiling plugin source files into a verified `.jdp` plugin package.
 */
data class PluginCompileRequest(
    val pluginId: String,
    val displayName: String = pluginId,
    val version: String = "1.0.0",
    val abiVersion: Int = 1,
    val languageId: String,
    val sources: Map<String, String>,
    val hostSdk: HostSdkDescriptor? = null,
    val requestedCapabilities: Set<String> = emptySet(),
    val optionalCapabilities: Set<String> = emptySet(),
    val entryModule: String = pluginId,
    val pluginKind: String = "generic",
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val resourceLimits: DynamoPluginResourceLimits = DynamoPluginResourceLimits(),
    val includeDebugInfo: Boolean = true,
    val contributionJson: String = "",
    val parameterSchemaJson: String = "",
    val assets: Map<String, ByteArray> = emptyMap(),
    val metadata: Map<String, String> = emptyMap()
) {
    init {
        require(pluginId.isNotBlank()) { "pluginId must not be blank" }
        require(version.isNotBlank()) { "version must not be blank" }
        require(abiVersion > 0) { "abiVersion must be > 0 (was $abiVersion)" }
        require(languageId.isNotBlank()) { "languageId must not be blank" }
        require(sources.isNotEmpty()) { "sources must not be empty" }
        require(entryModule.isNotBlank()) { "entryModule must not be blank" }
    }
}
