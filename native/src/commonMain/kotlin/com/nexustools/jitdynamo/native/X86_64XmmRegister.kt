package com.nexustools.jitdynamo.native

/**
 * x86_64 SSE2 128-bit XMM registers (XMM0..XMM15) with hardware encoding indices (0..15).
 */
internal enum class X86_64XmmRegister(val code: Int) {
    XMM0(0),
    XMM1(1),
    XMM2(2),
    XMM3(3),
    XMM4(4),
    XMM5(5),
    XMM6(6),
    XMM7(7),
    XMM8(8),
    XMM9(9),
    XMM10(10),
    XMM11(11),
    XMM12(12),
    XMM13(13),
    XMM14(14),
    XMM15(15);

    val low3: Int
        get() = code and 0x7

    val extBit: Int
        get() = (code ushr 3) and 0x1

    val isExtended: Boolean
        get() = code >= 8
}
