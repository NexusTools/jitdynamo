package com.nexustools.jitdynamo.ir

/**
 * Hierarchical namespace/package container preserving nested namespaces, types, functions, and exports.
 */
data class DynamoNamespaceDecl(
    val name: String,
    val canonicalName: String = name,
    val originalName: String = name,
    val namespaces: List<DynamoNamespaceDecl> = emptyList(),
    val classes: List<DynamoClassDecl> = emptyList(),
    val interfaces: List<DynamoInterfaceDecl> = emptyList(),
    val enums: List<DynamoEnumDecl> = emptyList(),
    val functions: List<DynamoFunctionDecl> = emptyList(),
    val constants: Map<String, Any?> = emptyMap(),
    val properties: List<DynamoFieldDecl> = emptyList(),
    val exports: List<DynamoExportDecl> = emptyList(),
    val reExports: List<DynamoReExportDecl> = emptyList(),
    val docComment: String? = null,
    val sourceSpan: DynamoSourceSpan? = null
) {
    fun allFunctions(): List<DynamoFunctionDecl> = buildList {
        for (fn in functions) fn.collectWithNested(this)
        for (cls in classes) addAll(cls.allFunctions())
        for (en in enums) addAll(en.allFunctions())
        for (ns in namespaces) addAll(ns.allFunctions())
    }
}
