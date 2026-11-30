package com.nexustools.jitdynamo.ir

/**
 * Precompiled regular expression descriptor stored in [DynamoConstantPool.regexDescriptors].
 */
data class DynamoRegexDescriptor(
    val pattern: String,
    val flags: String = "",
    val dialect: DynamoRegexDialect = DynamoRegexDialect.ECMASCRIPT,
    val delimiter: Char = '/',
    val namedGroups: Map<String, Int> = emptyMap()
)
