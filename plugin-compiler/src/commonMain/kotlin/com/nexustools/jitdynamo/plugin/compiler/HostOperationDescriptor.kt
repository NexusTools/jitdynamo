package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Describes a single callable operation inside a [HostCapabilityDescriptor].
 */
data class HostOperationDescriptor(
    val name: String,
    val paramTypes: Map<String, DynamoType> = emptyMap(),
    val returnType: DynamoType = DynamoType.Void,
    val description: String = ""
) {
    init {
        require(name.isNotBlank()) { "Host operation name must not be blank" }
    }
}
