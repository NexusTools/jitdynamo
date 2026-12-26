package com.nexustools.jitdynamo.ir

import kotlin.math.abs
import kotlin.math.exp

/**
 * Pure-Kotlin IEEE-754 double-precision error function (`erf`) using the fdlibm/Sun
 * rational Chebyshev polynomial decomposition so IR constant folding and interpreter
 * execution agree bit-for-bit across all platforms.
 */
object ErfApproximation {
    private const val ERX = 8.45062911510467529297e-01
    private const val EFX = 1.28379167095512586316e-01
    private const val EFX8 = 1.02703333676410069053e+00

    private const val PP0 = 1.28379167095512558561e-01
    private const val PP1 = -3.25042107247001499370e-01
    private const val PP2 = -2.84817495755985104766e-02
    private const val PP3 = -5.77027029648944159157e-03
    private const val PP4 = -2.37630166566501626084e-05

    private const val QQ1 = 3.97917223959155352819e-01
    private const val QQ2 = 6.50222499887672944485e-02
    private const val QQ3 = 5.08130628187576562776e-03
    private const val QQ4 = 1.32494738004321644526e-04
    private const val QQ5 = -3.96022827877536812320e-06

    private const val PA0 = -2.36211856075265944077e-03
    private const val PA1 = 4.14856118683748331666e-01
    private const val PA2 = -3.72207876035701323847e-01
    private const val PA3 = 3.18346619901161753674e-01
    private const val PA4 = -1.10894694282396677476e-01
    private const val PA5 = 3.54783043256182359371e-02
    private const val PA6 = -2.16637559486879084300e-03

    private const val QA1 = 1.06420880400844228286e-01
    private const val QA2 = 5.40397917702171048935e-01
    private const val QA3 = 7.18286544141962662868e-02
    private const val QA4 = 1.26171219808761642112e-01
    private const val QA5 = 1.36370839120290507362e-02
    private const val QA6 = 1.19844998467991074170e-02

    private const val RA0 = -9.86494403484714822705e-03
    private const val RA1 = -6.93858572707181764372e-01
    private const val RA2 = -1.05586262253232909814e+01
    private const val RA3 = -6.23753324503260060396e+01
    private const val RA4 = -1.62396669462573470355e+02
    private const val RA5 = -1.84605092906711035994e+02
    private const val RA6 = -8.12874355063065934246e+01
    private const val RA7 = -9.81432934416914548592e+00

    private const val SA1 = 1.96512716674392571292e+01
    private const val SA2 = 1.37657754143519042600e+02
    private const val SA3 = 4.34565877475229228821e+02
    private const val SA4 = 6.45387271733267880336e+02
    private const val SA5 = 4.29008140027567833386e+02
    private const val SA6 = 1.08635005541779435134e+02
    private const val SA7 = 6.57024977031928170135e+00
    private const val SA8 = -6.04244152148580987438e-02

    private const val RB0 = -9.86494292470009928597e-03
    private const val RB1 = -7.99283237680523006574e-01
    private const val RB2 = -1.77579549177547519889e+01
    private const val RB3 = -1.60636384855821916062e+02
    private const val RB4 = -6.37566443368389627722e+02
    private const val RB5 = -1.02509513161107724954e+03
    private const val RB6 = -4.83519191608651397019e+02

    private const val SB1 = 3.03380607434824582924e+01
    private const val SB2 = 3.25792512996573918826e+02
    private const val SB3 = 1.53672958608443695994e+03
    private const val SB4 = 3.19985821950859553908e+03
    private const val SB5 = 2.55305040643316442583e+03
    private const val SB6 = 4.74528541206955367215e+02
    private const val SB7 = -2.24409524465858183362e+01

    fun erf(x: Double): Double {
        if (x.isNaN()) return x
        if (x == 0.0) return x
        val ax = abs(x)
        if (ax < 0.84375) {
            if (ax < 3.725290298461914e-9) {
                if (ax < 1.3877787807814457e-17) {
                    return 0.125 * (8.0 * x + EFX8 * x)
                }
                return x + EFX * x
            }
            val z = x * x
            val r = PP0 + z * (PP1 + z * (PP2 + z * (PP3 + z * PP4)))
            val s = 1.0 + z * (QQ1 + z * (QQ2 + z * (QQ3 + z * (QQ4 + z * QQ5))))
            val y = r / s
            return x + x * y
        }
        if (ax < 1.25) {
            val s2 = ax - 1.0
            val p = PA0 + s2 * (PA1 + s2 * (PA2 + s2 * (PA3 + s2 * (PA4 + s2 * (PA5 + s2 * PA6)))))
            val q = 1.0 + s2 * (QA1 + s2 * (QA2 + s2 * (QA3 + s2 * (QA4 + s2 * (QA5 + s2 * QA6)))))
            val r = ERX + p / q
            return if (x >= 0.0) r else -r
        }
        if (ax < 6.0) {
            val s = 1.0 / (ax * ax)
            val rPoly: Double
            val sPoly: Double
            if (ax < 2.857142857142857) {
                rPoly = RA0 + s * (RA1 + s * (RA2 + s * (RA3 + s * (RA4 + s * (RA5 + s * (RA6 + s * RA7))))))
                sPoly = 1.0 + s * (SA1 + s * (SA2 + s * (SA3 + s * (SA4 + s * (SA5 + s * (SA6 + s * (SA7 + s * SA8)))))))
            } else {
                rPoly = RB0 + s * (RB1 + s * (RB2 + s * (RB3 + s * (RB4 + s * (RB5 + s * RB6)))))
                sPoly = 1.0 + s * (SB1 + s * (SB2 + s * (SB3 + s * (SB4 + s * (SB5 + s * (SB6 + s * SB7))))))
            }
            val z = Double.fromBits(ax.toRawBits() and -0x100000000L)
            val r = exp(-z * z - 0.5625) * exp((z - ax) * (z + ax) + rPoly / sPoly)
            val res = 1.0 - r / ax
            return if (x >= 0.0) res else -res
        }
        return if (x >= 0.0) 1.0 else -1.0
    }
}
