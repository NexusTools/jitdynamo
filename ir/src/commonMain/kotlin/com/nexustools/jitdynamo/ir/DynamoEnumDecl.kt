package com.nexustools.jitdynamo.ir

/**
 * Enum declaration supporting both unit enums and Int/String backed enums.
 */
data class DynamoEnumDecl(
    val name: String,
    val packageName: String = "",
    val backingType: DynamoType? = null,
    val interfaces: List<String> = emptyList(),
    val entries: List<DynamoEnumEntryDecl> = emptyList(),
    val methods: List<DynamoMethodDecl> = emptyList(),
    val staticMethods: List<DynamoMethodDecl> = emptyList(),
    val constants: Map<String, Any?> = emptyMap(),
    val annotations: List<DynamoAnnotation> = emptyList(),
    val sourceSpan: DynamoSourceSpan? = null,
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val isExported: Boolean = true,
    val reflection: DynamoReflectionMetadata? = null,
    val docComment: String? = null
) {
    val qualifiedName: String
        get() = if (packageName.isEmpty()) name else "$packageName.$name"

    fun allFunctions(): List<DynamoFunctionDecl> = buildList {
        for (m in methods) m.function.collectWithNested(this)
        for (sm in staticMethods) sm.function.collectWithNested(this)
    }
}
