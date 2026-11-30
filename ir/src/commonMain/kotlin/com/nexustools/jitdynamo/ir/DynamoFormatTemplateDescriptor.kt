package com.nexustools.jitdynamo.ir

/**
 * Pre-parsed format/pack/date template descriptor stored in [DynamoConstantPool.formatTemplates].
 */
data class DynamoFormatTemplateDescriptor(
    val kind: DynamoFormatTemplateKind,
    val rawPattern: String,
    val segments: List<String> = emptyList()
)
