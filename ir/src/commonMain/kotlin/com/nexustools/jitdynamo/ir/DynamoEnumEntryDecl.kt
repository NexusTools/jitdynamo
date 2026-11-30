package com.nexustools.jitdynamo.ir

/**
 * Single case inside a [DynamoEnumDecl] with an optional primitive/string backing value.
 */
data class DynamoEnumEntryDecl(
    val name: String,
    val backingValue: Any? = null
)
