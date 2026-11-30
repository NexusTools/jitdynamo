package com.nexustools.jitdynamo.ir

/**
 * Function/method parameter metadata including optional default value initializer and by-ref flag.
 */
data class DynamoParamDecl(
    val name: String,
    val type: DynamoType = DynamoType.Dynamic,
    val defaultValueFunctionId: String? = null,
    val isVariadic: Boolean = false,
    val isByRef: Boolean = false,
    val annotations: List<DynamoAnnotation> = emptyList(),
    val defaultValue: Any? = null,
    val hasDefaultValue: Boolean = false
)
