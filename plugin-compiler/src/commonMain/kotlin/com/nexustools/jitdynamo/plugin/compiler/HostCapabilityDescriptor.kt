package com.nexustools.jitdynamo.plugin.compiler

/**
 * Describes a host capability namespace and the operations it exposes to sandboxed plugins.
 */
data class HostCapabilityDescriptor(
    val capabilityId: String,
    val description: String = "",
    val operations: List<HostOperationDescriptor> = emptyList()
) {
    init {
        require(capabilityId.isNotBlank()) { "capabilityId must not be blank" }
    }

    fun findOperation(name: String): HostOperationDescriptor? =
        operations.firstOrNull { it.name == name }
}
