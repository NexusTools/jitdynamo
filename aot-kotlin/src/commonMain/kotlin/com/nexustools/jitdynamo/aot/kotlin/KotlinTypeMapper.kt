package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Maps [DynamoType] descriptors to Kotlin Multiplatform source types, default literals, and coercions.
 */
object KotlinTypeMapper {
    fun mapType(type: DynamoType): String = when (type) {
        DynamoType.Void -> "Unit"
        DynamoType.Bool -> "Boolean"
        DynamoType.I8 -> "Byte"
        DynamoType.U8 -> "UByte"
        DynamoType.I16 -> "Short"
        DynamoType.I32 -> "Int"
        DynamoType.I64 -> "Long"
        DynamoType.F32 -> "Float"
        DynamoType.F64 -> "Double"
        DynamoType.Str -> "String"
        DynamoType.Dynamic -> "Any?"
        is DynamoType.Ref -> mapRefType(type.fqn)
        is DynamoType.GenericRef -> {
            val base = mapRefType(type.fqn)
            if (type.typeArguments.isEmpty()) {
                base
            } else {
                val args = type.typeArguments.joinToString(", ") { mapType(it) }
                "$base<$args>"
            }
        }
        is DynamoType.Union -> {
            val hasVoid = type.types.any { it == DynamoType.Void }
            val nonVoid = type.types.filter { it != DynamoType.Void }
            when {
                type.types.size == 1 -> mapType(type.types[0])
                hasVoid && nonVoid.size == 1 -> {
                    val base = mapType(nonVoid[0])
                    if (base.endsWith("?")) base else "$base?"
                }
                else -> "Any?"
            }
        }
        is DynamoType.ArrayOf -> when (type.elementType) {
            DynamoType.F64 -> "DoubleArray"
            DynamoType.I32 -> "IntArray"
            DynamoType.I64 -> "LongArray"
            DynamoType.F32 -> "FloatArray"
            DynamoType.I8, DynamoType.U8 -> "ByteArray"
            DynamoType.Void -> "Array<Any?>"
            else -> "Array<${mapType(type.elementType)}>"
        }
        is DynamoType.MapOf -> {
            val k = if (type.keyType == DynamoType.Void) "Any?" else mapType(type.keyType)
            val v = if (type.valueType == DynamoType.Void) "Any?" else mapType(type.valueType)
            "Map<$k, $v>"
        }
        is DynamoType.Tuple -> "List<Any?>"
        is DynamoType.Nullable -> {
            val base = mapType(type.inner)
            if (base.endsWith("?")) base else "$base?"
        }
        is DynamoType.ByRef -> {
            val elem = if (type.inner == DynamoType.Void) "Any?" else mapType(type.inner)
            "Array<$elem>"
        }
        is DynamoType.TypeVar -> KotlinIdentifierSanitizer.sanitizeTypeName(type.name)
        is DynamoType.FunctionType -> {
            val params = type.paramTypes.joinToString(", ") { mapType(it) }
            val prefix = if (type.isAsync) "suspend " else ""
            "$prefix($params) -> ${mapType(type.returnType)}"
        }
    }

    fun mapVariableType(type: DynamoType): String =
        if (type == DynamoType.Void) "Any?" else mapType(type)

    fun mapRefType(fqn: String): String = when (fqn) {
        "java.lang.Object", "kotlin.Any", "Any" -> "Any"
        "java.lang.String", "kotlin.String", "String" -> "String"
        "kotlin.Byte", "java.lang.Byte" -> "Byte"
        "kotlin.UByte" -> "UByte"
        "kotlin.Short", "java.lang.Short" -> "Short"
        "kotlin.Int", "java.lang.Integer" -> "Int"
        "kotlin.Long", "java.lang.Long" -> "Long"
        "kotlin.Float", "java.lang.Float" -> "Float"
        "kotlin.Double", "java.lang.Double" -> "Double"
        "kotlin.Boolean", "java.lang.Boolean" -> "Boolean"
        "kotlin.Unit", "java.lang.Void" -> "Unit"
        "kotlin.ByteArray" -> "ByteArray"
        "kotlin.IntArray" -> "IntArray"
        "kotlin.LongArray" -> "LongArray"
        "kotlin.DoubleArray" -> "DoubleArray"
        "kotlin.FloatArray" -> "FloatArray"
        "kotlin.ShortArray" -> "ShortArray"
        "kotlin.BooleanArray" -> "BooleanArray"
        "java.util.List", "kotlin.collections.List" -> "List"
        "kotlin.collections.MutableList" -> "MutableList"
        "java.util.Map", "kotlin.collections.Map" -> "Map"
        "kotlin.collections.MutableMap" -> "MutableMap"
        "java.util.Set", "kotlin.collections.Set" -> "Set"
        "kotlin.collections.MutableSet" -> "MutableSet"
        else -> KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(fqn)
    }

    fun defaultLiteral(type: DynamoType): String = when (type) {
        DynamoType.Void -> "Unit"
        DynamoType.Bool -> "false"
        DynamoType.I8 -> "0.toByte()"
        DynamoType.U8 -> "0u.toUByte()"
        DynamoType.I16 -> "0.toShort()"
        DynamoType.I32 -> "0"
        DynamoType.I64 -> "0L"
        DynamoType.F32 -> "0.0f"
        DynamoType.F64 -> "0.0"
        DynamoType.Str -> "\"\""
        else -> "null"
    }

    fun initialPropertyLiteral(type: DynamoType): String = when (type) {
        DynamoType.Void -> "Unit"
        DynamoType.Bool -> "false"
        DynamoType.I8 -> "0.toByte()"
        DynamoType.U8 -> "0u.toUByte()"
        DynamoType.I16 -> "0.toShort()"
        DynamoType.I32 -> "0"
        DynamoType.I64 -> "0L"
        DynamoType.F32 -> "0.0f"
        DynamoType.F64 -> "0.0"
        DynamoType.Str -> "\"\""
        DynamoType.Dynamic, is DynamoType.Nullable -> "null"
        is DynamoType.ArrayOf -> when (type.elementType) {
            DynamoType.F64 -> "DoubleArray(0)"
            DynamoType.I32 -> "IntArray(0)"
            DynamoType.I64 -> "LongArray(0)"
            DynamoType.F32 -> "FloatArray(0)"
            DynamoType.I8, DynamoType.U8 -> "ByteArray(0)"
            else -> "emptyArray()"
        }
        is DynamoType.MapOf -> "emptyMap()"
        is DynamoType.Tuple -> "emptyList()"
        else -> "null"
    }

    fun dynamoTypeExpr(type: DynamoType): String = when (type) {
        DynamoType.Void -> "com.nexustools.jitdynamo.ir.DynamoType.Void"
        DynamoType.Bool -> "com.nexustools.jitdynamo.ir.DynamoType.Bool"
        DynamoType.I8 -> "com.nexustools.jitdynamo.ir.DynamoType.I8"
        DynamoType.U8 -> "com.nexustools.jitdynamo.ir.DynamoType.U8"
        DynamoType.I16 -> "com.nexustools.jitdynamo.ir.DynamoType.I16"
        DynamoType.I32 -> "com.nexustools.jitdynamo.ir.DynamoType.I32"
        DynamoType.I64 -> "com.nexustools.jitdynamo.ir.DynamoType.I64"
        DynamoType.F32 -> "com.nexustools.jitdynamo.ir.DynamoType.F32"
        DynamoType.F64 -> "com.nexustools.jitdynamo.ir.DynamoType.F64"
        DynamoType.Str -> "com.nexustools.jitdynamo.ir.DynamoType.Str"
        DynamoType.Dynamic -> "com.nexustools.jitdynamo.ir.DynamoType.Dynamic"
        is DynamoType.Ref -> "com.nexustools.jitdynamo.ir.DynamoType.Ref(\"${KotlinIdentifierSanitizer.escapeStringLiteral(type.fqn)}\")"
        is DynamoType.GenericRef -> {
            val args = type.typeArguments.joinToString(", ") { dynamoTypeExpr(it) }
            "com.nexustools.jitdynamo.ir.DynamoType.GenericRef(\"${KotlinIdentifierSanitizer.escapeStringLiteral(type.fqn)}\", listOf($args))"
        }
        is DynamoType.Union -> {
            val elems = type.types.joinToString(", ") { dynamoTypeExpr(it) }
            "com.nexustools.jitdynamo.ir.DynamoType.Union(listOf($elems))"
        }
        is DynamoType.ArrayOf -> "com.nexustools.jitdynamo.ir.DynamoType.ArrayOf(${dynamoTypeExpr(type.elementType)})"
        is DynamoType.MapOf -> "com.nexustools.jitdynamo.ir.DynamoType.MapOf(${dynamoTypeExpr(type.keyType)}, ${dynamoTypeExpr(type.valueType)})"
        is DynamoType.Tuple -> {
            val elems = type.elements.joinToString(", ") { dynamoTypeExpr(it) }
            "com.nexustools.jitdynamo.ir.DynamoType.Tuple(listOf($elems))"
        }
        is DynamoType.Nullable -> "com.nexustools.jitdynamo.ir.DynamoType.Nullable(${dynamoTypeExpr(type.inner)})"
        is DynamoType.ByRef -> "com.nexustools.jitdynamo.ir.DynamoType.ByRef(${dynamoTypeExpr(type.inner)})"
        is DynamoType.TypeVar -> {
            val bounds = type.upperBounds.joinToString(", ") { dynamoTypeExpr(it) }
            "com.nexustools.jitdynamo.ir.DynamoType.TypeVar(\"${KotlinIdentifierSanitizer.escapeStringLiteral(type.name)}\", listOf($bounds))"
        }
        is DynamoType.FunctionType -> {
            val params = type.paramTypes.joinToString(", ") { dynamoTypeExpr(it) }
            "com.nexustools.jitdynamo.ir.DynamoType.FunctionType(listOf($params), ${dynamoTypeExpr(type.returnType)}, ${type.isAsync})"
        }
    }

    fun coerceExpr(expr: String, fromType: DynamoType, toType: DynamoType): String {
        if (fromType == toType) return expr
        if (toType == DynamoType.Void) return expr
        if (toType == DynamoType.Dynamic || (toType is DynamoType.Union && mapType(toType) == "Any?")) return expr
        return when (toType) {
            DynamoType.Bool -> when (fromType) {
                DynamoType.Bool -> expr
                DynamoType.I8 -> "(($expr) != 0.toByte())"
                DynamoType.U8 -> "(($expr) != 0u.toUByte())"
                DynamoType.I16 -> "(($expr) != 0.toShort())"
                DynamoType.I32 -> "(($expr) != 0)"
                DynamoType.I64 -> "(($expr) != 0L)"
                DynamoType.F32 -> "(($expr) != 0.0f && !($expr).isNaN())"
                DynamoType.F64 -> "(($expr) != 0.0 && !($expr).isNaN())"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toBoolean($expr)"
            }
            DynamoType.I8 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1.toByte() else 0.toByte())"
                DynamoType.I8 -> expr
                DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64 -> "($expr).toByte()"
                DynamoType.F32, DynamoType.F64 -> "($expr).toInt().toByte()"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toInt($expr).toByte()"
            }
            DynamoType.U8 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1u.toUByte() else 0u.toUByte())"
                DynamoType.U8 -> expr
                DynamoType.I8, DynamoType.I16, DynamoType.I32, DynamoType.I64 -> "($expr).toUByte()"
                DynamoType.F32, DynamoType.F64 -> "($expr).toInt().toUByte()"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toInt($expr).toUByte()"
            }
            DynamoType.I16 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1.toShort() else 0.toShort())"
                DynamoType.I16 -> expr
                DynamoType.I8, DynamoType.U8, DynamoType.I32, DynamoType.I64 -> "($expr).toShort()"
                DynamoType.F32, DynamoType.F64 -> "($expr).toInt().toShort()"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toInt($expr).toShort()"
            }
            DynamoType.I32 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1 else 0)"
                DynamoType.I32 -> expr
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "($expr).toInt()"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toInt($expr)"
            }
            DynamoType.I64 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1L else 0L)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.F32, DynamoType.F64 -> "($expr).toLong()"
                DynamoType.I64 -> expr
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toLong($expr)"
            }
            DynamoType.F32 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1.0f else 0.0f)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F64 -> "($expr).toFloat()"
                DynamoType.F32 -> expr
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toDouble($expr).toFloat()"
            }
            DynamoType.F64 -> when (fromType) {
                DynamoType.Bool -> "(if ($expr) 1.0 else 0.0)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32 -> "($expr).toDouble()"
                DynamoType.F64 -> expr
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toDouble($expr)"
            }
            DynamoType.Str -> when (fromType) {
                DynamoType.Str -> expr
                DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16,
                DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "($expr).toString()"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.toStringValue($expr)"
            }
            is DynamoType.Nullable -> {
                val targetName = mapType(toType)
                when (toType.inner) {
                    DynamoType.Bool -> if (fromType == DynamoType.Bool) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.Bool)} })"
                    DynamoType.I8 -> if (fromType == DynamoType.I8) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.I8)} })"
                    DynamoType.U8 -> if (fromType == DynamoType.U8) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.U8)} })"
                    DynamoType.I16 -> if (fromType == DynamoType.I16) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.I16)} })"
                    DynamoType.I32 -> if (fromType == DynamoType.I32) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.I32)} })"
                    DynamoType.I64 -> if (fromType == DynamoType.I64) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.I64)} })"
                    DynamoType.F32 -> if (fromType == DynamoType.F32) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.F32)} })"
                    DynamoType.F64 -> if (fromType == DynamoType.F64) expr else "(($expr)?.let { ${coerceExpr("it", DynamoType.Dynamic, DynamoType.F64)} })"
                    DynamoType.Str -> "(($expr)?.toString())"
                    else -> "(($expr) as $targetName)"
                }
            }
            is DynamoType.ArrayOf -> {
                val targetName = mapType(toType)
                if (fromType is DynamoType.Ref && mapRefType(fromType.fqn) == targetName) {
                    expr
                } else {
                    "(($expr) as $targetName)"
                }
            }
            else -> "(($expr) as ${mapType(toType)})"
        }
    }
}
