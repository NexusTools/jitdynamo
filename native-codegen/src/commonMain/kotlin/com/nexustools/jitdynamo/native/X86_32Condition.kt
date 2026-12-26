package com.nexustools.jitdynamo.native

/**
 * IA-32 Jcc / SETcc condition codes (low 4 bits of opcode).
 */
internal enum class X86_32Condition(val code: Int) {
    O(0x0),
    NO(0x1),
    B(0x2),
    AE(0x3),
    E(0x4),
    NE(0x5),
    BE(0x6),
    A(0x7),
    S(0x8),
    NS(0x9),
    P(0xA),
    NP(0xB),
    L(0xC),
    GE(0xD),
    LE(0xE),
    G(0xF),
    Z(0x4),
    NZ(0x5);

    fun invert(): X86_32Condition = when (this) {
        E, Z -> NE
        NE, NZ -> E
        L -> GE
        GE -> L
        LE -> G
        G -> LE
        B -> AE
        AE -> B
        BE -> A
        A -> BE
        S -> NS
        NS -> S
        P -> NP
        NP -> P
        O -> NO
        NO -> O
    }
}
