package com.nexustools.jitdynamo.ir

/**
 * Class or interface method declaration backed by a [DynamoFunctionDecl].
 */
data class DynamoMethodDecl(
    val name: String,
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val modifiers: Set<DynamoModifier> = emptySet(),
    val function: DynamoFunctionDecl,
    val annotations: List<DynamoAnnotation> = emptyList()
)
