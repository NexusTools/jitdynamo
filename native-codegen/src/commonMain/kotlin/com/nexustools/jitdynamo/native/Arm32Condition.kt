package com.nexustools.jitdynamo.native

/**
 * ARM32 4-bit condition codes (bits 31..28 of ARM instructions).
 */
internal enum class Arm32Condition(val code: Int) {
    EQ(0x0),
    NE(0x1),
    CS(0x2),
    CC(0x3),
    MI(0x4),
    PL(0x5),
    VS(0x6),
    VC(0x7),
    HI(0x8),
    LS(0x9),
    GE(0xA),
    LT(0xB),
    GT(0xC),
    LE(0xD),
    AL(0xE);

    fun invert(): Arm32Condition = when (this) {
        EQ -> NE
        NE -> EQ
        CS -> CC
        CC -> CS
        MI -> PL
        PL -> MI
        VS -> VC
        VC -> VS
        HI -> LS
        LS -> HI
        GE -> LT
        LT -> GE
        GT -> LE
        LE -> GT
        AL -> AL
    }
}
