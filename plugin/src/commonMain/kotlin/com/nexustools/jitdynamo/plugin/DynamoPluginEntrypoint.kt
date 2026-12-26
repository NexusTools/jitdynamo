package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Declarative entrypoint descriptor exported by a plugin manifest.
 */
data class DynamoPluginEntrypoint(
    val name: String,
    val moduleName: String,
    val functionId: String,
    val paramTypes: List<DynamoType> = emptyList(),
    val returnType: DynamoType = DynamoType.Dynamic
) {
    init {
        require(name.isNotBlank()) { "Entrypoint name must not be blank" }
        require(moduleName.isNotBlank()) { "Entrypoint moduleName must not be blank" }
        require(functionId.isNotBlank()) { "Entrypoint functionId must not be blank" }
    }
}
