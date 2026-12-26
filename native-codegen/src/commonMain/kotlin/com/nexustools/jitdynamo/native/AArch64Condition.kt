package com.nexustools.jitdynamo.native

/**
 * AArch64 4-bit condition codes for B.cond and CSET/CSINC.
 */
internal enum class AArch64Condition(val code: Int) {
    EQ(0x0),
    NE(0x1),
    HS(0x2),
    LO(0x3),
    HI(0x8),
    LS(0x9),
    GE(0xA),
    LT(0xB),
    GT(0xC),
    LE(0xD);

    fun invert(): AArch64Condition = when (this) {
        EQ -> NE
        NE -> EQ
        HS -> LO
        LO -> HS
        HI -> LS
        LS -> HI
        GE -> LT
        LT -> GE
        GT -> LE
        LE -> GT
    }
}
