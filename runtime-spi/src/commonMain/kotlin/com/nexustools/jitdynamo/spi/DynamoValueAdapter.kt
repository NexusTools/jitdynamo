package com.nexustools.jitdynamo.spi

/**
 * Helpers for unwrapping [DynamoForeignValue] and [DynamoShapeObject] instances into host Kotlin views.
 */
object DynamoValueAdapter {
    private const val MAX_UNWRAP_DEPTH = 8

    fun toHostValue(value: Any?): Any? = unwrap(value, 0)

    private fun unwrap(value: Any?, depth: Int): Any? {
        if (value == null || depth >= MAX_UNWRAP_DEPTH) return value
        if (value is DynamoForeignValue) {
            val prim = value.unwrapPrimitiveOrNull()
            if (prim != null && prim !== value) {
                return unwrap(prim, depth + 1)
            }
            value.asForeignBytes()?.let { return it }
            value.asForeignList()?.let { return it }
            value.asForeignMap()?.let { return it }
            value.asForeignShapeObject()?.let { return it }
            value.asForeignCallable()?.let { return it }
            value.asForeignString()?.let { return it }
            value.asForeignBool()?.let { return it }
            val asLong = value.asForeignLong()
            val asDouble = value.asForeignDouble()
            if (asLong != null && (asDouble == null || asLong.toDouble() == asDouble)) {
                return asLong
            }
            if (asDouble != null) return asDouble
            if (asLong != null) return asLong
            return value
        }
        return value
    }

    fun toListOrNull(value: Any?): List<Any?>? = when (value) {
        null -> null
        is List<*> -> value
        is Array<*> -> value.asList()
        is DynamoForeignValue -> value.asForeignList() ?: run {
            val prim = value.unwrapPrimitiveOrNull()
            if (prim != null && prim !== value) toListOrNull(prim) else null
        }
        is Iterable<*> -> value.toList()
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    fun toMapOrNull(value: Any?): Map<String, Any?>? = when (value) {
        null -> null
        is Map<*, *> -> {
            if (value.keys.all { it is String }) {
                value as Map<String, Any?>
            } else {
                val out = LinkedHashMap<String, Any?>(value.size)
                for ((k, v) in value) {
                    if (k != null) out[k.toString()] = v
                }
                out
            }
        }
        is DynamoForeignValue -> value.asForeignMap() ?: run {
            val shape = value.asForeignShapeObject()
            if (shape is Map<*, *>) return toMapOrNull(shape)
            val prim = value.unwrapPrimitiveOrNull()
            if (prim != null && prim !== value) toMapOrNull(prim) else null
        }
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    fun toCallableOrNull(value: Any?): DynamoCallable? = when (value) {
        null -> null
        is DynamoCallable -> value
        is DynamoForeignValue -> value.asForeignCallable() ?: run {
            val prim = value.unwrapPrimitiveOrNull()
            if (prim != null && prim !== value) toCallableOrNull(prim) else null
        }
        is Function0<*> -> object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any? =
                value.invoke()
        }
        is Function1<*, *> -> object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any? {
                val argArray = Array<Any?>(args.size) { i -> args[i] }
                return (value as (Array<Any?>) -> Any?).invoke(argArray)
            }
        }
        else -> null
    }
}
