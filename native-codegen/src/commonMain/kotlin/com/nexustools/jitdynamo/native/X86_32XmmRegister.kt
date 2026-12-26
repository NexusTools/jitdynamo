package com.nexustools.jitdynamo.native

/**
 * IA-32 SSE2 128-bit XMM registers (XMM0..XMM7) with hardware encoding indices (0..7).
 */
internal enum class X86_32XmmRegister(val code: Int) {
    XMM0(0),
    XMM1(1),
    XMM2(2),
    XMM3(3),
    XMM4(4),
    XMM5(5),
    XMM6(6),
    XMM7(7)
}
