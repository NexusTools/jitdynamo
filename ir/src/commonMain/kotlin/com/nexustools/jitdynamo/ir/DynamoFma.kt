package com.nexustools.jitdynamo.ir

import kotlin.math.abs

/**
 * Pure-Kotlin IEEE-754 fused multiply-add (`a * b + c`) using Veltkamp splitting and TwoProd/TwoSum
 * error-free transformations with exponent scaling so IR constant folding and interpreter execution
 * agree across all targets without overflow or premature rounding on normal values.
 */
object DynamoFma {
    private const val VELTKAMP_SPLIT = 134217729.0 // 2^27 + 1
    private const val SCALE_UP = 1.3407807929942597e154 // 2^512
    private const val SCALE_DOWN = 7.458340731200207e-155 // 2^-512

    fun fma(a: Double, b: Double, c: Double): Double {
        if (a.isNaN() || b.isNaN() || c.isNaN()) return Double.NaN
        if (a.isInfinite() || b.isInfinite()) {
            return (a * b) + c
        }
        if (c.isInfinite()) return c
        if (a == 0.0 || b == 0.0) {
            return (a * b) + c
        }

        val absA = abs(a)
        val absB = abs(b)
        val absC = abs(c)
        val needsScale = absA > 1e150 || absB > 1e150 || absC > 1e290 ||
            absA < 1e-150 || absB < 1e-150

        if (needsScale) {
            var sa = a
            var sb = b
            var sc = c
            var shiftExp = 0
            if (absA > 1e150) {
                sa *= SCALE_DOWN
                shiftExp += 512
            } else if (absA < 1e-150) {
                sa *= SCALE_UP
                shiftExp -= 512
            }
            if (absB > 1e150) {
                sb *= SCALE_DOWN
                shiftExp += 512
            } else if (absB < 1e-150) {
                sb *= SCALE_UP
                shiftExp -= 512
            }
            if (shiftExp > 0) {
                sc *= SCALE_DOWN
                if (shiftExp > 512) sc *= SCALE_DOWN
            } else if (shiftExp < 0) {
                if (absC < 1e150) {
                    sc *= SCALE_UP
                    if (shiftExp < -512) {
                        if (abs(sc) < 1e150) {
                            sc *= SCALE_UP
                        } else {
                            return c
                        }
                    }
                } else {
                    return c
                }
            }
            var res = fmaUnscaled(sa, sb, sc)
            var rem = shiftExp
            while (rem >= 512) {
                res *= SCALE_UP
                rem -= 512
            }
            while (rem <= -512) {
                res *= SCALE_DOWN
                rem += 512
            }
            return res
        }

        return fmaUnscaled(a, b, c)
    }

    private fun fmaUnscaled(a: Double, b: Double, c: Double): Double {
        val p = a * b
        val ca = VELTKAMP_SPLIT * a
        val aHi = ca - (ca - a)
        val aLo = a - aHi
        val cb = VELTKAMP_SPLIT * b
        val bHi = cb - (cb - b)
        val bLo = b - bHi
        val pErr = ((aHi * bHi - p) + aHi * bLo + aLo * bHi) + aLo * bLo

        val s = p + c
        val v = s - p
        val sErr = (p - (s - v)) + (c - v)

        return s + (pErr + sErr)
    }
}
