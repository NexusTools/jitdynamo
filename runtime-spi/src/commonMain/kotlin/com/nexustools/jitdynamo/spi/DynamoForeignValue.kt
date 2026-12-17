package com.nexustools.jitdynamo.spi

/**
 * Language-agnostic cross-runtime bridge value exposing typed, structural, and callable views
 * without coupling guest runtime implementations.
 */
interface DynamoForeignValue {
    val foreignLanguageTag: String
    val foreignKind: Int get() = FOREIGN_KIND_UNKNOWN
    fun unwrapPrimitiveOrNull(): Any?
    fun asForeignBool(): Boolean?
    fun asForeignLong(): Long?
    fun asForeignLongRaw(): Long = asForeignLong() ?: 0L
    fun asForeignDouble(): Double?
    fun asForeignDoubleRaw(): Double = asForeignDouble() ?: Double.NaN
    fun asForeignString(): String?
    fun asForeignBytes(): ByteArray? = null
    fun asForeignList(): List<Any?>? = null
    fun asForeignMap(): Map<String, Any?>? = null
    fun asForeignShapeObject(): DynamoShapeObject? = null
    fun asForeignCallable(): DynamoCallable? = null

    companion object {
        const val FOREIGN_KIND_UNKNOWN = -1
        const val FOREIGN_KIND_NULL = 0
        const val FOREIGN_KIND_BOOL = 1
        const val FOREIGN_KIND_LONG = 2
        const val FOREIGN_KIND_DOUBLE = 3
        const val FOREIGN_KIND_STRING = 4
        const val FOREIGN_KIND_BYTES = 5
        const val FOREIGN_KIND_LIST = 6
        const val FOREIGN_KIND_MAP = 7
        const val FOREIGN_KIND_SHAPE = 8
        const val FOREIGN_KIND_CALLABLE = 9
        const val FOREIGN_KIND_OPAQUE = 10
    }
}
