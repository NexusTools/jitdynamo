package com.nexustools.jitdynamo.native

/**
 * 64-bit x86_64 general-purpose registers with hardware encoding indices (0..15).
 */
internal enum class X86_64Register(val code: Int) {
    RAX(0),
    RCX(1),
    RDX(2),
    RBX(3),
    RSP(4),
    RBP(5),
    RSI(6),
    RDI(7),
    R8(8),
    R9(9),
    R10(10),
    R11(11),
    R12(12),
    R13(13),
    R14(14),
    R15(15);

    val low3: Int
        get() = code and 0x7

    val extBit: Int
        get() = (code ushr 3) and 0x1

    val isExtended: Boolean
        get() = code >= 8
}
