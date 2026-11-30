package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Maps [DynamoType] descriptors to Java 11+ source type names, default literals, and coercion expressions.
 */
object JavaTypeMapper {
    fun mapType(type: DynamoType, boxed: Boolean = false): String = when (type) {
        DynamoType.Void -> if (boxed) "Void" else "void"
        DynamoType.Bool -> if (boxed) "Boolean" else "boolean"
        DynamoType.I8 -> if (boxed) "Byte" else "byte"
        DynamoType.U8 -> if (boxed) "Integer" else "int"
        DynamoType.I16 -> if (boxed) "Short" else "short"
        DynamoType.I32 -> if (boxed) "Integer" else "int"
        DynamoType.I64 -> if (boxed) "Long" else "long"
        DynamoType.F32 -> if (boxed) "Float" else "float"
        DynamoType.F64 -> if (boxed) "Double" else "double"
        DynamoType.Str -> "String"
        DynamoType.Dynamic -> "Object"
        is DynamoType.Ref -> mapRefType(type.fqn)
        is DynamoType.GenericRef -> {
            val base = mapRefType(type.fqn)
            if (type.typeArguments.isEmpty()) {
                base
            } else {
                val args = type.typeArguments.joinToString(", ") { arg ->
                    if (arg == DynamoType.Void) "Void" else mapType(arg, boxed = true)
                }
                "$base<$args>"
            }
        }
        is DynamoType.Union -> {
            val nonVoid = type.types.filter { it != DynamoType.Void }
            when {
                type.types.size == 1 -> mapType(type.types[0], boxed = boxed)
                type.types.size == 2 && nonVoid.size == 1 -> mapType(nonVoid[0], boxed = true)
                else -> "Object"
            }
        }
        is DynamoType.ArrayOf -> {
            val component = if (type.elementType == DynamoType.Void) {
                "Object"
            } else {
                mapType(type.elementType, boxed = false)
            }
            "$component[]"
        }
        is DynamoType.MapOf -> {
            val k = if (type.keyType == DynamoType.Void) "Object" else mapType(type.keyType, boxed = true)
            val v = if (type.valueType == DynamoType.Void) "Object" else mapType(type.valueType, boxed = true)
            "java.util.Map<$k, $v>"
        }
        is DynamoType.Tuple -> "java.util.List<Object>"
        is DynamoType.Nullable -> {
            if (type.inner == DynamoType.Void) "Void" else mapType(type.inner, boxed = true)
        }
        is DynamoType.ByRef -> {
            val inner = if (type.inner == DynamoType.Void) "Object" else mapType(type.inner, boxed = true)
            "java.util.concurrent.atomic.AtomicReference<$inner>"
        }
        is DynamoType.TypeVar -> JavaIdentifierSanitizer.sanitizeTypeName(type.name)
        is DynamoType.FunctionType -> "java.util.function.Function<Object[], Object>"
    }

    fun mapVariableType(type: DynamoType): String =
        if (type == DynamoType.Void) "Object" else mapType(type, boxed = false)

    fun mapRefType(fqn: String): String = when (fqn) {
        "java.lang.Object", "kotlin.Any", "Any" -> "Object"
        "java.lang.String", "kotlin.String", "String" -> "String"
        "kotlin.Byte", "java.lang.Byte" -> "byte"
        "kotlin.Short", "java.lang.Short" -> "short"
        "kotlin.Int", "java.lang.Integer" -> "int"
        "kotlin.Long", "java.lang.Long" -> "long"
        "kotlin.Float", "java.lang.Float" -> "float"
        "kotlin.Double", "java.lang.Double" -> "double"
        "kotlin.Boolean", "java.lang.Boolean" -> "boolean"
        "kotlin.Unit", "java.lang.Void" -> "Void"
        "kotlin.ByteArray" -> "byte[]"
        "kotlin.IntArray" -> "int[]"
        "kotlin.LongArray" -> "long[]"
        "kotlin.DoubleArray" -> "double[]"
        "kotlin.FloatArray" -> "float[]"
        "kotlin.ShortArray" -> "short[]"
        "kotlin.BooleanArray" -> "boolean[]"
        "kotlin.collections.List", "kotlin.collections.MutableList", "java.util.List" -> "java.util.List"
        "kotlin.collections.Map", "kotlin.collections.MutableMap", "java.util.Map" -> "java.util.Map"
        "kotlin.collections.Set", "kotlin.collections.MutableSet", "java.util.Set" -> "java.util.Set"
        else -> JavaIdentifierSanitizer.sanitizeQualifiedTypeName(fqn)
    }

    fun defaultLiteral(type: DynamoType): String = when (type) {
        DynamoType.Void -> "null"
        DynamoType.Bool -> "false"
        DynamoType.I8 -> "((byte) 0)"
        DynamoType.U8 -> "0"
        DynamoType.I16 -> "((short) 0)"
        DynamoType.I32 -> "0"
        DynamoType.I64 -> "0L"
        DynamoType.F32 -> "0.0f"
        DynamoType.F64 -> "0.0"
        else -> "null"
    }

    fun dynamoTypeExpr(type: DynamoType): String = when (type) {
        DynamoType.Void -> "com.nexustools.jitdynamo.ir.DynamoType.Void.INSTANCE"
        DynamoType.Bool -> "com.nexustools.jitdynamo.ir.DynamoType.Bool.INSTANCE"
        DynamoType.I8 -> "com.nexustools.jitdynamo.ir.DynamoType.I8.INSTANCE"
        DynamoType.U8 -> "com.nexustools.jitdynamo.ir.DynamoType.U8.INSTANCE"
        DynamoType.I16 -> "com.nexustools.jitdynamo.ir.DynamoType.I16.INSTANCE"
        DynamoType.I32 -> "com.nexustools.jitdynamo.ir.DynamoType.I32.INSTANCE"
        DynamoType.I64 -> "com.nexustools.jitdynamo.ir.DynamoType.I64.INSTANCE"
        DynamoType.F32 -> "com.nexustools.jitdynamo.ir.DynamoType.F32.INSTANCE"
        DynamoType.F64 -> "com.nexustools.jitdynamo.ir.DynamoType.F64.INSTANCE"
        DynamoType.Str -> "com.nexustools.jitdynamo.ir.DynamoType.Str.INSTANCE"
        DynamoType.Dynamic -> "com.nexustools.jitdynamo.ir.DynamoType.Dynamic.INSTANCE"
        is DynamoType.Ref -> "new com.nexustools.jitdynamo.ir.DynamoType.Ref(\"${JavaIdentifierSanitizer.escapeStringLiteral(type.fqn)}\")"
        is DynamoType.GenericRef -> {
            val args = type.typeArguments.joinToString(", ") { dynamoTypeExpr(it) }
            "new com.nexustools.jitdynamo.ir.DynamoType.GenericRef(\"${JavaIdentifierSanitizer.escapeStringLiteral(type.fqn)}\", java.util.Arrays.asList($args))"
        }
        is DynamoType.Union -> {
            val elems = type.types.joinToString(", ") { dynamoTypeExpr(it) }
            "new com.nexustools.jitdynamo.ir.DynamoType.Union(java.util.Arrays.asList($elems))"
        }
        is DynamoType.ArrayOf -> "new com.nexustools.jitdynamo.ir.DynamoType.ArrayOf(${dynamoTypeExpr(type.elementType)})"
        is DynamoType.MapOf -> "new com.nexustools.jitdynamo.ir.DynamoType.MapOf(${dynamoTypeExpr(type.keyType)}, ${dynamoTypeExpr(type.valueType)})"
        is DynamoType.Tuple -> {
            val elems = type.elements.joinToString(", ") { dynamoTypeExpr(it) }
            "new com.nexustools.jitdynamo.ir.DynamoType.Tuple(java.util.Arrays.asList($elems))"
        }
        is DynamoType.Nullable -> "new com.nexustools.jitdynamo.ir.DynamoType.Nullable(${dynamoTypeExpr(type.inner)})"
        is DynamoType.ByRef -> "new com.nexustools.jitdynamo.ir.DynamoType.ByRef(${dynamoTypeExpr(type.inner)})"
        is DynamoType.TypeVar -> {
            val bounds = type.upperBounds.joinToString(", ") { dynamoTypeExpr(it) }
            "new com.nexustools.jitdynamo.ir.DynamoType.TypeVar(\"${JavaIdentifierSanitizer.escapeStringLiteral(type.name)}\", java.util.Arrays.asList($bounds))"
        }
        is DynamoType.FunctionType -> {
            val params = type.paramTypes.joinToString(", ") { dynamoTypeExpr(it) }
            "new com.nexustools.jitdynamo.ir.DynamoType.FunctionType(java.util.Arrays.asList($params), ${dynamoTypeExpr(type.returnType)}, ${type.isAsync})"
        }
    }

    fun coerceExpr(expr: String, fromType: DynamoType, toType: DynamoType): String {
        if (fromType == toType) return expr
        if (toType == DynamoType.Void) return expr
        if (toType == DynamoType.Dynamic || isObjectBackedUnion(toType)) {
            return boxToObject(expr, fromType)
        }
        return when (toType) {
            DynamoType.Bool -> when (fromType) {
                DynamoType.Bool -> expr
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64 -> "(($expr) != 0)"
                DynamoType.F32 -> "(($expr) != 0.0f && !Float.isNaN($expr))"
                DynamoType.F64 -> "(($expr) != 0.0 && !Double.isNaN($expr))"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toBoolean($expr)"
            }
            DynamoType.I8 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? (byte) 1 : (byte) 0)"
                DynamoType.I8 -> expr
                DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "((byte) ($expr))"
                else -> "((byte) com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toInt($expr))"
            }
            DynamoType.U8 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? 1 : 0)"
                DynamoType.U8 -> expr
                DynamoType.I8, DynamoType.I16, DynamoType.I32, DynamoType.I64 -> "((($expr)) & 0xFF)"
                DynamoType.F32, DynamoType.F64 -> "(((int) ($expr)) & 0xFF)"
                else -> "(com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toInt($expr) & 0xFF)"
            }
            DynamoType.I16 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? (short) 1 : (short) 0)"
                DynamoType.I16 -> expr
                DynamoType.I8, DynamoType.U8, DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "((short) ($expr))"
                else -> "((short) com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toInt($expr))"
            }
            DynamoType.I32 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? 1 : 0)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16 -> "((int) ($expr))"
                DynamoType.I32 -> expr
                DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "((int) ($expr))"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toInt($expr)"
            }
            DynamoType.I64 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? 1L : 0L)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> "((long) ($expr))"
                DynamoType.I64 -> expr
                DynamoType.F32, DynamoType.F64 -> "((long) ($expr))"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toLong($expr)"
            }
            DynamoType.F32 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? 1.0f : 0.0f)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F64 -> "((float) ($expr))"
                DynamoType.F32 -> expr
                else -> "((float) com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toDouble($expr))"
            }
            DynamoType.F64 -> when (fromType) {
                DynamoType.Bool -> "(($expr) ? 1.0 : 0.0)"
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32 -> "((double) ($expr))"
                DynamoType.F64 -> expr
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toDouble($expr)"
            }
            DynamoType.Str -> when (fromType) {
                DynamoType.Str -> expr
                DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16,
                DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "String.valueOf($expr)"
                else -> "com.nexustools.jitdynamo.spi.DynamoValueCodec.INSTANCE.toStringValue($expr)"
            }
            is DynamoType.Nullable -> {
                val inner = toType.inner
                val boxedTarget = mapType(toType, boxed = true)
                when (inner) {
                    DynamoType.Bool -> when (fromType) {
                        DynamoType.Bool -> "Boolean.valueOf($expr)"
                        else -> "(($expr) == null ? null : Boolean.valueOf(${coerceExpr(expr, fromType, DynamoType.Bool)}))"
                    }
                    DynamoType.I8 -> when (fromType) {
                        DynamoType.I8 -> "Byte.valueOf($expr)"
                        else -> "(($expr) == null ? null : Byte.valueOf(${coerceExpr(expr, fromType, DynamoType.I8)}))"
                    }
                    DynamoType.I16 -> when (fromType) {
                        DynamoType.I16 -> "Short.valueOf($expr)"
                        else -> "(($expr) == null ? null : Short.valueOf(${coerceExpr(expr, fromType, DynamoType.I16)}))"
                    }
                    DynamoType.U8, DynamoType.I32 -> when (fromType) {
                        DynamoType.I32, DynamoType.U8 -> "Integer.valueOf($expr)"
                        DynamoType.I8, DynamoType.I16, DynamoType.I64, DynamoType.F32, DynamoType.F64 -> "Integer.valueOf((int) ($expr))"
                        else -> "(($expr) == null ? null : Integer.valueOf(${coerceExpr(expr, fromType, DynamoType.I32)}))"
                    }
                    DynamoType.I64 -> when (fromType) {
                        DynamoType.I64 -> "Long.valueOf($expr)"
                        DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.F32, DynamoType.F64 -> "Long.valueOf((long) ($expr))"
                        else -> "(($expr) == null ? null : Long.valueOf(${coerceExpr(expr, fromType, DynamoType.I64)}))"
                    }
                    DynamoType.F32 -> when (fromType) {
                        DynamoType.F32 -> "Float.valueOf($expr)"
                        else -> "(($expr) == null ? null : Float.valueOf(${coerceExpr(expr, fromType, DynamoType.F32)}))"
                    }
                    DynamoType.F64 -> when (fromType) {
                        DynamoType.F64 -> "Double.valueOf($expr)"
                        DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32 -> "Double.valueOf((double) ($expr))"
                        else -> "(($expr) == null ? null : Double.valueOf(${coerceExpr(expr, fromType, DynamoType.F64)}))"
                    }
                    DynamoType.Str -> "(($expr) == null ? null : String.valueOf($expr))"
                    else -> "(($boxedTarget) (${boxToObject(expr, fromType)}))"
                }
            }
            else -> {
                val targetName = mapType(toType, boxed = true)
                val boxedSource = boxToObject(expr, fromType)
                if (targetName == "Object") boxedSource else "(($targetName) ($boxedSource))"
            }
        }
    }

    private fun boxToObject(expr: String, fromType: DynamoType): String = when (fromType) {
        DynamoType.Void -> "null"
        DynamoType.Bool -> "Boolean.valueOf($expr)"
        DynamoType.I8 -> "Byte.valueOf($expr)"
        DynamoType.U8 -> "Integer.valueOf($expr)"
        DynamoType.I16 -> "Short.valueOf($expr)"
        DynamoType.I32 -> "Integer.valueOf($expr)"
        DynamoType.I64 -> "Long.valueOf($expr)"
        DynamoType.F32 -> "Float.valueOf($expr)"
        DynamoType.F64 -> "Double.valueOf($expr)"
        else -> expr
    }

    private fun isObjectBackedUnion(type: DynamoType): Boolean =
        type is DynamoType.Union && mapType(type, boxed = true) == "Object"
}
