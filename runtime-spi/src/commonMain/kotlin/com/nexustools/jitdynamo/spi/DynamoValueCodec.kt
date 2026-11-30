package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Type-safe runtime value conversions between Kotlin primitives/objects, [DynamoForeignValue], and [DynamoType].
 */
object DynamoValueCodec {
    fun toLong(value: Any?): Long = when (value) {
        null -> 0L
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is UByte -> value.toLong()
        is UShort -> value.toLong()
        is UInt -> value.toLong()
        is ULong -> value.toLong()
        is Boolean -> if (value) 1L else 0L
        is Double -> value.toLong()
        is Float -> value.toLong()
        is Char -> value.code.toLong()
        is String -> value.trim().toLongOrNull() ?: value.trim().toDoubleOrNull()?.toLong() ?: 0L
        is DynamoForeignValue -> {
            value.asForeignLong()
                ?: value.unwrapPrimitiveOrNull()?.let { if (it !== value) toLong(it) else null }
                ?: value.asForeignDouble()?.toLong()
                ?: value.asForeignBool()?.let { if (it) 1L else 0L }
                ?: value.asForeignString()?.let { toLong(it) }
                ?: throw DynamoException(value, "Cannot convert foreign value (${value.foreignLanguageTag}) to I64")
        }
        else -> throw DynamoException(value, "Cannot convert ${value::class.simpleName} to I64")
    }

    fun toInt(value: Any?): Int = toLong(value).toInt()

    fun toDouble(value: Any?): Double = when (value) {
        null -> 0.0
        is Double -> value
        is Float -> value.toDouble()
        is Long -> value.toDouble()
        is Int -> value.toDouble()
        is Short -> value.toDouble()
        is Byte -> value.toDouble()
        is UByte -> value.toDouble()
        is UShort -> value.toDouble()
        is UInt -> value.toDouble()
        is ULong -> value.toDouble()
        is Boolean -> if (value) 1.0 else 0.0
        is Char -> value.code.toDouble()
        is String -> value.trim().toDoubleOrNull() ?: Double.NaN
        is DynamoForeignValue -> {
            value.asForeignDouble()
                ?: value.unwrapPrimitiveOrNull()?.let { if (it !== value) toDouble(it) else null }
                ?: value.asForeignLong()?.toDouble()
                ?: value.asForeignBool()?.let { if (it) 1.0 else 0.0 }
                ?: value.asForeignString()?.let { toDouble(it) }
                ?: throw DynamoException(value, "Cannot convert foreign value (${value.foreignLanguageTag}) to F64")
        }
        else -> throw DynamoException(value, "Cannot convert ${value::class.simpleName} to F64")
    }

    fun toBool(value: Any?): Boolean = toBoolean(value)

    fun toBoolean(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Byte -> value.toInt() != 0
        is Short -> value.toInt() != 0
        is Int -> value != 0
        is Long -> value != 0L
        is UByte -> value.toInt() != 0
        is UShort -> value.toInt() != 0
        is UInt -> value != 0u
        is ULong -> value != 0uL
        is Float -> value != 0.0f && !value.isNaN()
        is Double -> value != 0.0 && !value.isNaN()
        is String -> value.isNotEmpty()
        is DynamoForeignValue -> {
            value.asForeignBool()
                ?: value.unwrapPrimitiveOrNull()?.let { if (it !== value) toBoolean(it) else null }
                ?: value.asForeignLong()?.let { it != 0L }
                ?: value.asForeignDouble()?.let { it != 0.0 && !it.isNaN() }
                ?: value.asForeignString()?.isNotEmpty()
                ?: true
        }
        else -> true
    }

    fun asStringOrNull(value: Any?): String? = when (value) {
        null -> null
        is String -> value
        is DynamoForeignValue -> value.asForeignString() ?: value.unwrapPrimitiveOrNull()?.let {
            if (it !== value) asStringOrNull(it) else null
        }
        else -> null
    }

    fun asBooleanOrNull(value: Any?): Boolean? = when (value) {
        null -> null
        is Boolean -> value
        is DynamoForeignValue -> value.asForeignBool() ?: value.unwrapPrimitiveOrNull()?.let {
            if (it !== value) asBooleanOrNull(it) else null
        }
        else -> null
    }

    fun toStringValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> value
        is DynamoForeignValue -> asStringOrNull(value)
            ?: value.unwrapPrimitiveOrNull()?.let { if (it !== value) toStringValue(it) else null }
            ?: value.asForeignLong()?.toString()
            ?: value.asForeignDouble()?.toString()
            ?: value.asForeignBool()?.toString()
            ?: value.toString()
        else -> value.toString()
    }

    fun boxTyped(rawBits: Long, rawDouble: Double, rawObj: Any?, type: DynamoType): Any? = when (type) {
        DynamoType.Void -> Unit
        DynamoType.Bool -> rawBits != 0L
        DynamoType.I8 -> rawBits.toByte()
        DynamoType.U8 -> rawBits.toInt() and 0xFF
        DynamoType.I16 -> rawBits.toShort()
        DynamoType.I32 -> rawBits.toInt()
        DynamoType.I64 -> rawBits
        DynamoType.F32 -> rawDouble.toFloat()
        DynamoType.F64 -> rawDouble
        DynamoType.Str -> asStringOrNull(rawObj) ?: rawObj?.toString()
        DynamoType.Dynamic,
        is DynamoType.Ref,
        is DynamoType.GenericRef,
        is DynamoType.Union,
        is DynamoType.ArrayOf,
        is DynamoType.MapOf,
        is DynamoType.Tuple,
        is DynamoType.Nullable,
        is DynamoType.ByRef,
        is DynamoType.TypeVar,
        is DynamoType.FunctionType -> rawObj
    }

    fun coerceToType(value: Any?, targetType: DynamoType): Any? = when (targetType) {
        DynamoType.Void -> Unit
        DynamoType.Bool -> toBoolean(value)
        DynamoType.I8 -> toLong(value).toByte()
        DynamoType.U8 -> toInt(value) and 0xFF
        DynamoType.I16 -> toLong(value).toShort()
        DynamoType.I32 -> toInt(value)
        DynamoType.I64 -> toLong(value)
        DynamoType.F32 -> toDouble(value).toFloat()
        DynamoType.F64 -> toDouble(value)
        DynamoType.Str -> {
            if (value == null) throw DynamoException(null, "Cannot coerce null to non-nullable Str")
            toStringValue(value)
        }
        DynamoType.Dynamic -> value
        is DynamoType.Nullable -> if (value == null) null else coerceToType(value, targetType.inner)
        is DynamoType.ByRef -> value
        is DynamoType.Ref,
        is DynamoType.GenericRef,
        is DynamoType.Union,
        is DynamoType.ArrayOf,
        is DynamoType.MapOf,
        is DynamoType.Tuple,
        is DynamoType.TypeVar,
        is DynamoType.FunctionType -> value
    }
}
