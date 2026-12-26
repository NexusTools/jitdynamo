package com.nexustools.jitdynamo.native

/**
 * ARM32 VFPv3-D16 64-bit floating-point registers (D0..D15).
 */
internal enum class Arm32FpRegister(val code: Int) {
    D0(0),
    D1(1),
    D2(2),
    D3(3),
    D4(4),
    D5(5),
    D6(6),
    D7(7),
    D8(8),
    D9(9),
    D10(10),
    D11(11),
    D12(12),
    D13(13),
    D14(14),
    D15(15)
}
