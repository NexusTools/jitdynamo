package com.nexustools.jitdynamo.spi

/**
 * Language-agnostic cross-runtime bridge value exposing typed, structural, and callable views
 * without coupling guest runtime implementations.
 */
interface DynamoForeignValue {
    val foreignLanguageTag: String
    fun unwrapPrimitiveOrNull(): Any?
    fun asForeignBool(): Boolean?
    fun asForeignLong(): Long?
    fun asForeignDouble(): Double?
    fun asForeignString(): String?
    fun asForeignBytes(): ByteArray? = null
    fun asForeignList(): List<Any?>? = null
    fun asForeignMap(): Map<String, Any?>? = null
    fun asForeignShapeObject(): DynamoShapeObject? = null
    fun asForeignCallable(): DynamoCallable? = null
}
