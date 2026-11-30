package com.nexustools.jitdynamo.ir

/**
 * Language-agnostic type system for Dynamo IR values, fields, parameters, and return signatures.
 */
sealed class DynamoType {
    data object Void : DynamoType()
    data object Bool : DynamoType()
    data object I8 : DynamoType()
    data object U8 : DynamoType()
    data object I16 : DynamoType()
    data object I32 : DynamoType()
    data object I64 : DynamoType()
    data object F32 : DynamoType()
    data object F64 : DynamoType()
    data object Str : DynamoType()
    data object Dynamic : DynamoType()
    data class Ref(val fqn: String) : DynamoType()
    data class GenericRef(val fqn: String, val typeArguments: List<DynamoType>) : DynamoType()
    data class Union(val types: List<DynamoType>) : DynamoType()
    data class ArrayOf(val elementType: DynamoType) : DynamoType()
    data class MapOf(val keyType: DynamoType, val valueType: DynamoType) : DynamoType()
    data class Tuple(val elements: List<DynamoType>) : DynamoType()
    data class Nullable(val inner: DynamoType) : DynamoType()
    data class ByRef(val inner: DynamoType) : DynamoType()
    data class TypeVar(val name: String, val upperBounds: List<DynamoType> = emptyList()) : DynamoType()
    data class FunctionType(
        val paramTypes: List<DynamoType>,
        val returnType: DynamoType,
        val isAsync: Boolean = false
    ) : DynamoType()

    fun isPrimitiveNumeric(): Boolean = when (this) {
        Bool, I8, U8, I16, I32, I64, F32, F64 -> true
        else -> false
    }

    fun isIntegerLike(): Boolean = when (this) {
        Bool, I8, U8, I16, I32, I64 -> true
        else -> false
    }

    fun isFloatingPoint(): Boolean = this == F32 || this == F64
}
