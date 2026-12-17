package com.nexustools.jitdynamo.ir

actual object DynamoPlatformNumbers {
    actual val hasDistinctNumericBoxing: Boolean = true

    actual fun numericKindOrNull(value: Any?): DynamoNumericKind? = when (value) {
        is Byte -> DynamoNumericKind.BYTE
        is Short -> DynamoNumericKind.SHORT
        is Int -> DynamoNumericKind.INT
        is Long -> DynamoNumericKind.LONG
        is Float -> DynamoNumericKind.FLOAT
        is Double -> DynamoNumericKind.DOUBLE
        else -> null
    }

    actual fun isFloatingPoint(value: Any?): Boolean = value is Double || value is Float

    actual fun isIntegral32OrSmaller(value: Any?): Boolean = value is Int || value is Short || value is Byte

    actual fun isByte(value: Any?): Boolean = value is Byte

    actual fun isShort(value: Any?): Boolean = value is Short

    actual fun isInt(value: Any?): Boolean = value is Int

    actual fun isFloat(value: Any?): Boolean = value is Float

    actual fun isDoubleOrFloat(value: Any?): Boolean = value is Double || value is Float

    actual fun formatF64Canonical(value: Double): String = value.toString()
}
