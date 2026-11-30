package com.nexustools.jitdynamo.ir

/**
 * Language-neutral attribute / annotation descriptor attached to types, fields, and methods.
 */
data class DynamoAnnotation(
    val fqn: String,
    val arguments: Map<String, Any?> = emptyMap()
)
