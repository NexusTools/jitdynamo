package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.bytecode.DynamoIrProfile

/**
 * Metadata, capability requirements, resource limits, and entrypoints describing a `.jdp` plugin package.
 */
data class DynamoPluginManifest(
    val pluginId: String,
    val displayName: String,
    val version: String,
    val abiVersion: Int = 1,
    val entryModule: String,
    val entrypoints: List<DynamoPluginEntrypoint> = emptyList(),
    val requiredCapabilities: Set<String> = emptySet(),
    val optionalCapabilities: Set<String> = emptySet(),
    val contributionJson: String = "",
    val resourceLimits: DynamoPluginResourceLimits = DynamoPluginResourceLimits(),
    val irProfile: DynamoIrProfile = DynamoIrProfile.SANDBOXED_PLUGIN,
    val sourceLanguage: String = "dynamo-ir",
    val pluginKind: String = "generic",
    val hostSdkId: String = "",
    val hostSdkVersion: String = "",
    val parameterSchemaJson: String = ""
) {
    init {
        require(pluginId.isNotBlank()) { "pluginId must not be blank" }
        require(version.isNotBlank()) { "version must not be blank" }
        require(abiVersion > 0) { "abiVersion must be > 0 (was $abiVersion)" }
        require(entryModule.isNotBlank()) { "entryModule must not be blank" }
    }
}
