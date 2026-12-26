package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Declares an entrypoint function signature that a plugin targeting a [HostSdkDescriptor]
 * may or must export.
 */
data class HostEntrypointContract(
    val name: String,
    val paramTypes: Map<String, DynamoType> = emptyMap(),
    val returnType: DynamoType = DynamoType.Void,
    val required: Boolean = true,
    val description: String = ""
) {
    init {
        require(name.isNotBlank()) { "Entrypoint contract name must not be blank" }
    }
}
