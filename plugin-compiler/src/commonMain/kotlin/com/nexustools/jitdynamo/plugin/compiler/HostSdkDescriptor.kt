package com.nexustools.jitdynamo.plugin.compiler

/**
 * Complete description of a host application's plugin SDK contract: capabilities, entrypoint
 * contracts, and shared types. Used for both compile-time validation and multi-language stub generation.
 */
data class HostSdkDescriptor(
    val sdkId: String,
    val sdkVersion: String = "1.0.0",
    val displayName: String = sdkId,
    val description: String = "",
    val capabilities: List<HostCapabilityDescriptor> = emptyList(),
    val entrypoints: List<HostEntrypointContract> = emptyList(),
    val types: List<HostTypeDescriptor> = emptyList()
) {
    init {
        require(sdkId.isNotBlank()) { "sdkId must not be blank" }
        require(sdkVersion.isNotBlank()) { "sdkVersion must not be blank" }
    }

    fun findCapability(capabilityId: String): HostCapabilityDescriptor? =
        capabilities.firstOrNull { it.capabilityId == capabilityId }

    fun findEntrypoint(name: String): HostEntrypointContract? =
        entrypoints.firstOrNull { it.name == name }

    fun findType(name: String): HostTypeDescriptor? =
        types.firstOrNull { it.name == name }
}
