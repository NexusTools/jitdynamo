package com.nexustools.jitdynamo.ir

import kotlin.math.truncate

@JsName("Math")
private external object JsMath {
    fun fround(x: Double): Double
}

actual object DynamoPlatformNumbers {
    actual val hasDistinctNumericBoxing: Boolean = false

    private fun isNegativeZero(v: Double): Boolean = v == 0.0 && 1.0 / v < 0.0

    actual fun numericKindOrNull(value: Any?): DynamoNumericKind? = when (value) {
        is Long -> DynamoNumericKind.LONG
        is Double -> if (isFloatingPoint(value)) DynamoNumericKind.DOUBLE else DynamoNumericKind.INT
        else -> null
    }

    actual fun isFloatingPoint(value: Any?): Boolean {
        if (value !is Double) return false
        return !value.isFinite() || value != truncate(value) || isNegativeZero(value) ||
            value < Int.MIN_VALUE.toDouble() || value > Int.MAX_VALUE.toDouble()
    }

    actual fun isIntegral32OrSmaller(value: Any?): Boolean {
        if (value !is Double) return false
        return value.isFinite() && value == truncate(value) && !isNegativeZero(value) &&
            value >= Int.MIN_VALUE.toDouble() && value <= Int.MAX_VALUE.toDouble()
    }

    actual fun isByte(value: Any?): Boolean =
        isIntegral32OrSmaller(value) && (value as Double) >= Byte.MIN_VALUE.toDouble() && value <= Byte.MAX_VALUE.toDouble()

    actual fun isShort(value: Any?): Boolean =
        isIntegral32OrSmaller(value) && (value as Double) >= Short.MIN_VALUE.toDouble() && value <= Short.MAX_VALUE.toDouble()

    actual fun isInt(value: Any?): Boolean = isIntegral32OrSmaller(value)

    actual fun isFloat(value: Any?): Boolean {
        if (value !is Double) return false
        return value.isNaN() || value.isInfinite() || JsMath.fround(value) == value
    }

    actual fun isDoubleOrFloat(value: Any?): Boolean = value is Double

    actual fun formatF64Canonical(value: Double): String {
        if (isNegativeZero(value)) return "-0.0"
        val s = value.toString()
        if (!value.isFinite()) return s
        return if ('.' in s || 'e' in s || 'E' in s) s else "$s.0"
    }
}
