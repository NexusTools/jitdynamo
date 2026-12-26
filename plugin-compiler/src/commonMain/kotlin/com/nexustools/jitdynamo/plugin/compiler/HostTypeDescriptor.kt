package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Describes a host-exposed structured type (record/object) or enum for SDK stub generation and validation.
 */
data class HostTypeDescriptor(
    val name: String,
    val description: String = "",
    val fields: Map<String, DynamoType> = emptyMap(),
    val enumValues: List<String> = emptyList()
) {
    init {
        require(name.isNotBlank()) { "Host type name must not be blank" }
    }

    val isEnum: Boolean
        get() = enumValues.isNotEmpty()
}
