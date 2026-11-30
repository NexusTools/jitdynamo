package com.nexustools.jitdynamo.ir

/**
 * Interface declaration mapped to real JVM/Kotlin/Java interfaces.
 */
data class DynamoInterfaceDecl(
    val name: String,
    val packageName: String = "",
    val superInterfaces: List<String> = emptyList(),
    val methods: List<DynamoMethodDecl> = emptyList(),
    val constants: Map<String, Any?> = emptyMap(),
    val annotations: List<DynamoAnnotation> = emptyList(),
    val sourceSpan: DynamoSourceSpan? = null,
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val isExported: Boolean = true,
    val typeParameters: List<String> = emptyList(),
    val properties: List<DynamoFieldDecl> = emptyList(),
    val reflection: DynamoReflectionMetadata? = null,
    val docComment: String? = null
) {
    val qualifiedName: String
        get() = if (packageName.isEmpty()) name else "$packageName.$name"
}
