package com.nexustools.jitdynamo.native

/**
 * ARM32 (AArch32 / ARMv7-A) 32-bit general-purpose registers (R0..R12, SP, LR, PC).
 */
internal enum class Arm32Register(val code: Int) {
    R0(0),
    R1(1),
    R2(2),
    R3(3),
    R4(4),
    R5(5),
    R6(6),
    R7(7),
    R8(8),
    R9(9),
    R10(10),
    R11(11),
    R12(12),
    SP(13),
    LR(14),
    PC(15)
}
