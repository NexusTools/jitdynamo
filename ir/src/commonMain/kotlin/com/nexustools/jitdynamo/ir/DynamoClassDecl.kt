package com.nexustools.jitdynamo.ir

/**
 * Full class declaration preserved across JVM bytecode, Native JIT, and 1:1 Kotlin/Java wrappers.
 */
data class DynamoClassDecl(
    val name: String,
    val packageName: String = "",
    val superClass: String? = null,
    val interfaces: List<String> = emptyList(),
    val modifiers: Set<DynamoModifier> = emptySet(),
    val typeParameters: List<String> = emptyList(),
    val fields: List<DynamoFieldDecl> = emptyList(),
    val staticFields: List<DynamoFieldDecl> = emptyList(),
    val constructors: List<DynamoConstructorDecl> = emptyList(),
    val methods: List<DynamoMethodDecl> = emptyList(),
    val staticMethods: List<DynamoMethodDecl> = emptyList(),
    val constants: Map<String, Any?> = emptyMap(),
    val annotations: List<DynamoAnnotation> = emptyList(),
    val sourceSpan: DynamoSourceSpan? = null,
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val isExported: Boolean = true,
    val traits: List<String> = emptyList(),
    val nestedClasses: List<DynamoClassDecl> = emptyList(),
    val reflection: DynamoReflectionMetadata? = null,
    val docComment: String? = null
) {
    val qualifiedName: String
        get() = if (packageName.isEmpty()) name else "$packageName.$name"

    fun allFunctions(): List<DynamoFunctionDecl> = buildList {
        for (ctor in constructors) ctor.function.collectWithNested(this)
        for (m in methods) m.function.collectWithNested(this)
        for (sm in staticMethods) sm.function.collectWithNested(this)
        for (nested in nestedClasses) addAll(nested.allFunctions())
    }
}
