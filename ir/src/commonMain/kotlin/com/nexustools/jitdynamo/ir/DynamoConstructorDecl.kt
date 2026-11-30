package com.nexustools.jitdynamo.ir

/**
 * Class constructor declaration backed by a [DynamoFunctionDecl].
 */
data class DynamoConstructorDecl(
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val function: DynamoFunctionDecl,
    val superArgCount: Int = 0,
    val annotations: List<DynamoAnnotation> = emptyList()
)
