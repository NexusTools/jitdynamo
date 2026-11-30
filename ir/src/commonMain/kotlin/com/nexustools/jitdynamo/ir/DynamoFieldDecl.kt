package com.nexustools.jitdynamo.ir

/**
 * Class or instance field declaration (supporting optional property hooks and initial values).
 */
data class DynamoFieldDecl(
    val name: String,
    val type: DynamoType = DynamoType.Dynamic,
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val modifiers: Set<DynamoModifier> = emptySet(),
    val initialValue: Any? = null,
    val hasExplicitInitializer: Boolean = false,
    val getterFunctionId: String? = null,
    val setterFunctionId: String? = null,
    val annotations: List<DynamoAnnotation> = emptyList(),
    val isOptional: Boolean = false,
    val reflection: DynamoReflectionMetadata? = null,
    val docComment: String? = null
)
