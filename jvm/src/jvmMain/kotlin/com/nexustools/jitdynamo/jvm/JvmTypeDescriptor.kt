package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * JVM type descriptor, internal name, generic signature, slot sizing, and method-signature utilities for [DynamoType].
 */
object JvmTypeDescriptor {
    const val OBJECT_INTERNAL = "java/lang/Object"
    const val OBJECT_DESC = "Ljava/lang/Object;"
    const val STRING_INTERNAL = "java/lang/String"
    const val STRING_DESC = "Ljava/lang/String;"
    const val THROWABLE_INTERNAL = "java/lang/Throwable"
    const val THROWABLE_DESC = "Ljava/lang/Throwable;"
    const val MAP_INTERNAL = "java/util/Map"
    const val MAP_DESC = "Ljava/util/Map;"

    fun toInternalName(fqn: String): String {
        val trimmed = fqn.trim()
        if (trimmed.startsWith("L") && trimmed.endsWith(";") && trimmed.length >= 3) {
            return trimmed.substring(1, trimmed.length - 1).replace('.', '/')
        }
        return trimmed.replace('.', '/')
    }

    fun toBinaryName(internalOrFqn: String): String = internalOrFqn.replace('/', '.')

    fun descriptorOf(type: DynamoType): String = when (type) {
        DynamoType.Void -> "V"
        DynamoType.Bool -> "Z"
        DynamoType.I8 -> "B"
        DynamoType.U8 -> "I"
        DynamoType.I16 -> "S"
        DynamoType.I32 -> "I"
        DynamoType.I64 -> "J"
        DynamoType.F32 -> "F"
        DynamoType.F64 -> "D"
        DynamoType.Str -> STRING_DESC
        DynamoType.Dynamic -> OBJECT_DESC
        is DynamoType.Ref -> refDescriptor(type.fqn)
        is DynamoType.GenericRef -> refDescriptor(type.fqn)
        is DynamoType.ArrayOf -> {
            val elem = if (type.elementType == DynamoType.Void) OBJECT_DESC else descriptorOf(type.elementType)
            "[$elem"
        }
        is DynamoType.MapOf -> MAP_DESC
        is DynamoType.Union -> OBJECT_DESC
        is DynamoType.Tuple -> OBJECT_DESC
        is DynamoType.Nullable -> boxedOrSelfDescriptor(type.inner)
        is DynamoType.ByRef -> OBJECT_DESC
        is DynamoType.TypeVar -> {
            val bound = type.upperBounds.firstOrNull()
            if (bound == null) {
                OBJECT_DESC
            } else {
                val boundDesc = descriptorOf(bound)
                if (boundDesc.startsWith("L") || boundDesc.startsWith("[")) boundDesc else OBJECT_DESC
            }
        }
        is DynamoType.FunctionType -> OBJECT_DESC
    }

    private fun refDescriptor(fqn: String): String {
        val internal = toInternalName(fqn)
        return if (internal.startsWith("[")) internal else "L$internal;"
    }

    private fun boxedOrSelfDescriptor(inner: DynamoType): String = when (inner) {
        DynamoType.Bool -> "Ljava/lang/Boolean;"
        DynamoType.I8 -> "Ljava/lang/Byte;"
        DynamoType.U8 -> "Ljava/lang/Integer;"
        DynamoType.I16 -> "Ljava/lang/Short;"
        DynamoType.I32 -> "Ljava/lang/Integer;"
        DynamoType.I64 -> "Ljava/lang/Long;"
        DynamoType.F32 -> "Ljava/lang/Float;"
        DynamoType.F64 -> "Ljava/lang/Double;"
        DynamoType.Void -> OBJECT_DESC
        else -> descriptorOf(inner)
    }

    fun methodDescriptor(paramTypes: List<DynamoType>, returnType: DynamoType): String = buildString {
        append('(')
        for (p in paramTypes) {
            append(if (p == DynamoType.Void) OBJECT_DESC else descriptorOf(p))
        }
        append(')')
        append(descriptorOf(returnType))
    }

    fun hasGenericType(type: DynamoType): Boolean = when (type) {
        is DynamoType.GenericRef -> true
        is DynamoType.MapOf -> true
        is DynamoType.TypeVar -> true
        is DynamoType.ArrayOf -> hasGenericType(type.elementType)
        is DynamoType.Nullable -> hasGenericType(type.inner)
        is DynamoType.ByRef -> hasGenericType(type.inner)
        is DynamoType.Tuple -> type.elements.any { hasGenericType(it) }
        is DynamoType.Union -> type.types.any { hasGenericType(it) }
        else -> false
    }

    fun genericFieldSignature(type: DynamoType, isTypeArgument: Boolean = false): String = when (type) {
        DynamoType.Void -> if (isTypeArgument) "Ljava/lang/Void;" else "V"
        DynamoType.Bool -> if (isTypeArgument) "Ljava/lang/Boolean;" else "Z"
        DynamoType.I8 -> if (isTypeArgument) "Ljava/lang/Byte;" else "B"
        DynamoType.U8 -> if (isTypeArgument) "Ljava/lang/Integer;" else "I"
        DynamoType.I16 -> if (isTypeArgument) "Ljava/lang/Short;" else "S"
        DynamoType.I32 -> if (isTypeArgument) "Ljava/lang/Integer;" else "I"
        DynamoType.I64 -> if (isTypeArgument) "Ljava/lang/Long;" else "J"
        DynamoType.F32 -> if (isTypeArgument) "Ljava/lang/Float;" else "F"
        DynamoType.F64 -> if (isTypeArgument) "Ljava/lang/Double;" else "D"
        DynamoType.Str -> STRING_DESC
        DynamoType.Dynamic -> OBJECT_DESC
        is DynamoType.Ref -> refDescriptor(type.fqn)
        is DynamoType.GenericRef -> {
            val internal = toInternalName(type.fqn)
            if (internal.startsWith("[")) {
                internal
            } else if (type.typeArguments.isEmpty()) {
                "L$internal;"
            } else {
                buildString {
                    append('L').append(internal).append('<')
                    for (arg in type.typeArguments) {
                        append(genericFieldSignature(arg, isTypeArgument = true))
                    }
                    append(">;")
                }
            }
        }
        is DynamoType.ArrayOf -> {
            val elem = if (type.elementType == DynamoType.Void) {
                OBJECT_DESC
            } else {
                genericFieldSignature(type.elementType, isTypeArgument = false)
            }
            "[$elem"
        }
        is DynamoType.MapOf -> buildString {
            append("Ljava/util/Map<")
            append(genericFieldSignature(type.keyType, isTypeArgument = true))
            append(genericFieldSignature(type.valueType, isTypeArgument = true))
            append(">;")
        }
        is DynamoType.Nullable -> {
            val boxed = boxedOrSelfDescriptor(type.inner)
            if (type.inner == DynamoType.Void || !isReferenceType(type.inner)) {
                boxed
            } else {
                genericFieldSignature(type.inner, isTypeArgument = isTypeArgument)
            }
        }
        is DynamoType.TypeVar -> "T${sanitizeTypeVarName(type.name)};"
        is DynamoType.Union,
        is DynamoType.Tuple,
        is DynamoType.ByRef,
        is DynamoType.FunctionType -> OBJECT_DESC
    }

    fun classGenericSignature(
        typeParameters: List<String>,
        superInternalName: String,
        interfaceInternals: List<String>
    ): String = buildString {
        if (typeParameters.isNotEmpty()) {
            append('<')
            for (tp in typeParameters) {
                append(sanitizeTypeVarName(tp)).append(":Ljava/lang/Object;")
            }
            append('>')
        }
        append('L').append(toInternalName(superInternalName)).append(';')
        for (iface in interfaceInternals) {
            append('L').append(toInternalName(iface)).append(';')
        }
    }

    fun methodGenericSignature(
        typeParameters: List<String>,
        paramTypes: List<DynamoType>,
        returnType: DynamoType
    ): String = buildString {
        if (typeParameters.isNotEmpty()) {
            append('<')
            for (tp in typeParameters) {
                append(sanitizeTypeVarName(tp)).append(":Ljava/lang/Object;")
            }
            append('>')
        }
        append('(')
        for (p in paramTypes) {
            append(if (p == DynamoType.Void) OBJECT_DESC else genericFieldSignature(p))
        }
        append(')')
        append(genericFieldSignature(returnType))
    }

    private fun sanitizeTypeVarName(raw: String): String = buildString {
        for (ch in raw) {
            if (ch.isLetterOrDigit() || ch == '_' || ch == '$') append(ch)
        }
    }.ifEmpty { "T" }

    fun slotSize(type: DynamoType): Int = when (type) {
        DynamoType.Void -> 0
        DynamoType.I64, DynamoType.F64 -> 2
        else -> 1
    }

    fun descriptorSlotSize(descriptor: String): Int = when (descriptor) {
        "V" -> 0
        "J", "D" -> 2
        else -> 1
    }

    fun parseMethodDescriptor(descriptor: String): Pair<List<String>, String> {
        require(descriptor.startsWith("(")) { "Invalid method descriptor: $descriptor" }
        val closeIdx = descriptor.indexOf(')')
        require(closeIdx > 0) { "Invalid method descriptor: $descriptor" }
        val params = ArrayList<String>()
        var i = 1
        while (i < closeIdx) {
            val start = i
            while (i < closeIdx && descriptor[i] == '[') {
                i++
            }
            if (i < closeIdx && descriptor[i] == 'L') {
                val semi = descriptor.indexOf(';', i)
                require(semi in (i + 1) until closeIdx) { "Invalid object type in descriptor: $descriptor" }
                i = semi + 1
            } else {
                require(i < closeIdx) { "Truncated array type in descriptor: $descriptor" }
                i++
            }
            params.add(descriptor.substring(start, i))
        }
        val ret = descriptor.substring(closeIdx + 1)
        require(ret.isNotEmpty()) { "Missing return type in descriptor: $descriptor" }
        return params to ret
    }

    fun parameterSlotCount(methodDescriptor: String): Int {
        val (params, _) = parseMethodDescriptor(methodDescriptor)
        var slots = 0
        for (p in params) {
            slots += descriptorSlotSize(p)
        }
        return slots
    }

    fun inferConstantType(value: Any?): DynamoType = when (value) {
        is Boolean -> DynamoType.Bool
        is Int, is Short, is Byte -> DynamoType.I32
        is Long -> DynamoType.I64
        is Double, is Float -> DynamoType.F64
        is String -> DynamoType.Str
        else -> DynamoType.Dynamic
    }

    fun isReferenceType(type: DynamoType): Boolean = when (type) {
        DynamoType.Void,
        DynamoType.Bool,
        DynamoType.I8,
        DynamoType.U8,
        DynamoType.I16,
        DynamoType.I32,
        DynamoType.I64,
        DynamoType.F32,
        DynamoType.F64 -> false
        else -> true
    }

    fun boxedInternalName(type: DynamoType): String? = when (type) {
        DynamoType.Bool -> "java/lang/Boolean"
        DynamoType.I8 -> "java/lang/Byte"
        DynamoType.U8 -> "java/lang/Integer"
        DynamoType.I16 -> "java/lang/Short"
        DynamoType.I32 -> "java/lang/Integer"
        DynamoType.I64 -> "java/lang/Long"
        DynamoType.F32 -> "java/lang/Float"
        DynamoType.F64 -> "java/lang/Double"
        else -> null
    }
}
