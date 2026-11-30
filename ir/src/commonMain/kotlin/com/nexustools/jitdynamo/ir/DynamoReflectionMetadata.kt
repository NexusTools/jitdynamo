package com.nexustools.jitdynamo.ir

/**
 * Source-language reflection metadata preserved alongside lowered/mangled IR symbols.
 */
data class DynamoReflectionMetadata(
    val originalName: String,
    val canonicalName: String = originalName,
    val originalNamespace: String = "",
    val originalQualifiedName: String = if (originalNamespace.isEmpty()) originalName else "$originalNamespace.$originalName",
    val docComment: String? = null,
    val sourceLanguage: String? = null,
    val attributes: Map<String, String> = emptyMap()
)
