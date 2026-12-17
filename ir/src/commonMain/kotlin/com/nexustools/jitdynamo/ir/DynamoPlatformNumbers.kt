package com.nexustools.jitdynamo.ir

/**
 * Platform-aware runtime numeric classification and canonical formatting helpers across JVM, Native, WasmJs, and JS.
 */
expect object DynamoPlatformNumbers {
    val hasDistinctNumericBoxing: Boolean
    fun numericKindOrNull(value: Any?): DynamoNumericKind?
    fun isFloatingPoint(value: Any?): Boolean
    fun isIntegral32OrSmaller(value: Any?): Boolean
    fun isByte(value: Any?): Boolean
    fun isShort(value: Any?): Boolean
    fun isInt(value: Any?): Boolean
    fun isFloat(value: Any?): Boolean
    fun isDoubleOrFloat(value: Any?): Boolean
    fun formatF64Canonical(value: Double): String
}
