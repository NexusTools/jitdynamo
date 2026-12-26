package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.ErfApproximation
import kotlin.math.truncate

/**
 * JVM bytecode math helpers for IR opcodes without a single `java.lang.Math` static method.
 */
object JvmMathSupport {
    const val INTERNAL_NAME = "com/nexustools/jitdynamo/jvm/JvmMathSupport"

    @JvmStatic
    fun erf(x: Double): Double = ErfApproximation.erf(x)

    @JvmStatic
    fun trunc(x: Double): Double = truncate(x)
}
