package com.nexustools.jitdynamo.native

/**
 * Target calling convention definitions for Native JIT code generation.
 */
sealed class NativeCallingConvention(
    val name: String,
    val shadowSpaceBytes: Int,
    val stackAlignmentBytes: Int,
    val redZoneBytes: Int
) {
    sealed class X86_64Abi(
        name: String,
        shadowSpaceBytes: Int,
        redZoneBytes: Int,
        internal val argGprs: List<X86_64Register>,
        internal val argXmms: List<X86_64XmmRegister>,
        internal val returnGpr: X86_64Register,
        internal val returnXmm: X86_64XmmRegister,
        internal val calleeSavedGprs: List<X86_64Register>,
        internal val calleeSavedXmms: List<X86_64XmmRegister>,
        internal val callerSavedGprs: List<X86_64Register>,
        internal val callerSavedXmms: List<X86_64XmmRegister>,
        internal val pinnedContextReg: X86_64Register
    ) : NativeCallingConvention(
        name = name,
        shadowSpaceBytes = shadowSpaceBytes,
        stackAlignmentBytes = 16,
        redZoneBytes = redZoneBytes
    )

    sealed class AArch64Abi(
        name: String,
        val platformRegX18Reserved: Boolean,
        internal val argGprs: List<AArch64Register>,
        internal val argFps: List<AArch64FpRegister>,
        internal val returnGpr: AArch64Register,
        internal val returnFp: AArch64FpRegister,
        internal val calleeSavedGprs: List<AArch64Register>,
        internal val calleeSavedFps: List<AArch64FpRegister>,
        internal val callerSavedGprs: List<AArch64Register>,
        internal val callerSavedFps: List<AArch64FpRegister>,
        internal val pinnedContextReg: AArch64Register
    ) : NativeCallingConvention(
        name = name,
        shadowSpaceBytes = 0,
        stackAlignmentBytes = 16,
        redZoneBytes = 0
    )

    sealed class Arm32Abi(
        name: String,
        val platformRegR9Reserved: Boolean,
        val softFpCAbi: Boolean,
        internal val argGprs: List<Arm32Register>,
        internal val returnGprLo: Arm32Register,
        internal val returnGprHi: Arm32Register,
        internal val returnFp: Arm32FpRegister,
        internal val calleeSavedGprs: List<Arm32Register>,
        internal val calleeSavedFps: List<Arm32FpRegister>,
        internal val callerSavedGprs: List<Arm32Register>,
        internal val callerSavedFps: List<Arm32FpRegister>,
        internal val pinnedContextReg: Arm32Register
    ) : NativeCallingConvention(
        name = name,
        shadowSpaceBytes = 0,
        stackAlignmentBytes = 8,
        redZoneBytes = 0
    )

    sealed class X86Abi(
        name: String,
        internal val returnGprLo: X86_32Register,
        internal val returnGprHi: X86_32Register,
        internal val calleeSavedGprs: List<X86_32Register>,
        internal val callerSavedGprs: List<X86_32Register>,
        internal val callerSavedXmms: List<X86_32XmmRegister>,
        internal val pinnedContextReg: X86_32Register
    ) : NativeCallingConvention(
        name = name,
        shadowSpaceBytes = 0,
        stackAlignmentBytes = 16,
        redZoneBytes = 0
    )

    data object Win64Abi : X86_64Abi(
        name = "Win64",
        shadowSpaceBytes = 32,
        redZoneBytes = 0,
        argGprs = listOf(
            X86_64Register.RCX,
            X86_64Register.RDX,
            X86_64Register.R8,
            X86_64Register.R9
        ),
        argXmms = listOf(
            X86_64XmmRegister.XMM0,
            X86_64XmmRegister.XMM1,
            X86_64XmmRegister.XMM2,
            X86_64XmmRegister.XMM3
        ),
        returnGpr = X86_64Register.RAX,
        returnXmm = X86_64XmmRegister.XMM0,
        calleeSavedGprs = listOf(
            X86_64Register.RBX,
            X86_64Register.RBP,
            X86_64Register.RDI,
            X86_64Register.RSI,
            X86_64Register.R12,
            X86_64Register.R13,
            X86_64Register.R14,
            X86_64Register.R15
        ),
        calleeSavedXmms = listOf(
            X86_64XmmRegister.XMM6,
            X86_64XmmRegister.XMM7,
            X86_64XmmRegister.XMM8,
            X86_64XmmRegister.XMM9,
            X86_64XmmRegister.XMM10,
            X86_64XmmRegister.XMM11,
            X86_64XmmRegister.XMM12,
            X86_64XmmRegister.XMM13,
            X86_64XmmRegister.XMM14,
            X86_64XmmRegister.XMM15
        ),
        callerSavedGprs = listOf(
            X86_64Register.RAX,
            X86_64Register.RCX,
            X86_64Register.RDX,
            X86_64Register.R8,
            X86_64Register.R9,
            X86_64Register.R10,
            X86_64Register.R11
        ),
        callerSavedXmms = listOf(
            X86_64XmmRegister.XMM0,
            X86_64XmmRegister.XMM1,
            X86_64XmmRegister.XMM2,
            X86_64XmmRegister.XMM3,
            X86_64XmmRegister.XMM4,
            X86_64XmmRegister.XMM5
        ),
        pinnedContextReg = X86_64Register.R12
    )

    data object SysVAmd64Abi : X86_64Abi(
        name = "SysV_AMD64",
        shadowSpaceBytes = 0,
        redZoneBytes = 128,
        argGprs = listOf(
            X86_64Register.RDI,
            X86_64Register.RSI,
            X86_64Register.RDX,
            X86_64Register.RCX,
            X86_64Register.R8,
            X86_64Register.R9
        ),
        argXmms = listOf(
            X86_64XmmRegister.XMM0,
            X86_64XmmRegister.XMM1,
            X86_64XmmRegister.XMM2,
            X86_64XmmRegister.XMM3,
            X86_64XmmRegister.XMM4,
            X86_64XmmRegister.XMM5,
            X86_64XmmRegister.XMM6,
            X86_64XmmRegister.XMM7
        ),
        returnGpr = X86_64Register.RAX,
        returnXmm = X86_64XmmRegister.XMM0,
        calleeSavedGprs = listOf(
            X86_64Register.RBX,
            X86_64Register.RBP,
            X86_64Register.R12,
            X86_64Register.R13,
            X86_64Register.R14,
            X86_64Register.R15
        ),
        calleeSavedXmms = emptyList(),
        callerSavedGprs = listOf(
            X86_64Register.RAX,
            X86_64Register.RCX,
            X86_64Register.RDX,
            X86_64Register.RSI,
            X86_64Register.RDI,
            X86_64Register.R8,
            X86_64Register.R9,
            X86_64Register.R10,
            X86_64Register.R11
        ),
        callerSavedXmms = X86_64XmmRegister.entries,
        pinnedContextReg = X86_64Register.R12
    )

    data object Aapcs64Abi : AArch64Abi(
        name = "AAPCS64",
        platformRegX18Reserved = false,
        argGprs = listOf(
            AArch64Register.X0,
            AArch64Register.X1,
            AArch64Register.X2,
            AArch64Register.X3,
            AArch64Register.X4,
            AArch64Register.X5,
            AArch64Register.X6,
            AArch64Register.X7
        ),
        argFps = listOf(
            AArch64FpRegister.D0,
            AArch64FpRegister.D1,
            AArch64FpRegister.D2,
            AArch64FpRegister.D3,
            AArch64FpRegister.D4,
            AArch64FpRegister.D5,
            AArch64FpRegister.D6,
            AArch64FpRegister.D7
        ),
        returnGpr = AArch64Register.X0,
        returnFp = AArch64FpRegister.D0,
        calleeSavedGprs = listOf(
            AArch64Register.X19,
            AArch64Register.X20,
            AArch64Register.X21,
            AArch64Register.X22,
            AArch64Register.X23,
            AArch64Register.X24,
            AArch64Register.X25,
            AArch64Register.X26,
            AArch64Register.X27,
            AArch64Register.X28,
            AArch64Register.X29,
            AArch64Register.X30
        ),
        calleeSavedFps = listOf(
            AArch64FpRegister.D8,
            AArch64FpRegister.D9,
            AArch64FpRegister.D10,
            AArch64FpRegister.D11,
            AArch64FpRegister.D12,
            AArch64FpRegister.D13,
            AArch64FpRegister.D14,
            AArch64FpRegister.D15
        ),
        callerSavedGprs = listOf(
            AArch64Register.X0,
            AArch64Register.X1,
            AArch64Register.X2,
            AArch64Register.X3,
            AArch64Register.X4,
            AArch64Register.X5,
            AArch64Register.X6,
            AArch64Register.X7,
            AArch64Register.X8,
            AArch64Register.X9,
            AArch64Register.X10,
            AArch64Register.X11,
            AArch64Register.X12,
            AArch64Register.X13,
            AArch64Register.X14,
            AArch64Register.X15,
            AArch64Register.X16,
            AArch64Register.X17,
            AArch64Register.X18
        ),
        callerSavedFps = listOf(
            AArch64FpRegister.D0,
            AArch64FpRegister.D1,
            AArch64FpRegister.D2,
            AArch64FpRegister.D3,
            AArch64FpRegister.D4,
            AArch64FpRegister.D5,
            AArch64FpRegister.D6,
            AArch64FpRegister.D7,
            AArch64FpRegister.D16,
            AArch64FpRegister.D17,
            AArch64FpRegister.D18,
            AArch64FpRegister.D19,
            AArch64FpRegister.D20,
            AArch64FpRegister.D21,
            AArch64FpRegister.D22,
            AArch64FpRegister.D23,
            AArch64FpRegister.D24,
            AArch64FpRegister.D25,
            AArch64FpRegister.D26,
            AArch64FpRegister.D27,
            AArch64FpRegister.D28,
            AArch64FpRegister.D29,
            AArch64FpRegister.D30,
            AArch64FpRegister.D31
        ),
        pinnedContextReg = AArch64Register.X19
    )

    data object DarwinArm64Abi : AArch64Abi(
        name = "Darwin_ARM64",
        platformRegX18Reserved = true,
        argGprs = listOf(
            AArch64Register.X0,
            AArch64Register.X1,
            AArch64Register.X2,
            AArch64Register.X3,
            AArch64Register.X4,
            AArch64Register.X5,
            AArch64Register.X6,
            AArch64Register.X7
        ),
        argFps = listOf(
            AArch64FpRegister.D0,
            AArch64FpRegister.D1,
            AArch64FpRegister.D2,
            AArch64FpRegister.D3,
            AArch64FpRegister.D4,
            AArch64FpRegister.D5,
            AArch64FpRegister.D6,
            AArch64FpRegister.D7
        ),
        returnGpr = AArch64Register.X0,
        returnFp = AArch64FpRegister.D0,
        calleeSavedGprs = listOf(
            AArch64Register.X19,
            AArch64Register.X20,
            AArch64Register.X21,
            AArch64Register.X22,
            AArch64Register.X23,
            AArch64Register.X24,
            AArch64Register.X25,
            AArch64Register.X26,
            AArch64Register.X27,
            AArch64Register.X28,
            AArch64Register.X29,
            AArch64Register.X30
        ),
        calleeSavedFps = listOf(
            AArch64FpRegister.D8,
            AArch64FpRegister.D9,
            AArch64FpRegister.D10,
            AArch64FpRegister.D11,
            AArch64FpRegister.D12,
            AArch64FpRegister.D13,
            AArch64FpRegister.D14,
            AArch64FpRegister.D15
        ),
        callerSavedGprs = listOf(
            AArch64Register.X0,
            AArch64Register.X1,
            AArch64Register.X2,
            AArch64Register.X3,
            AArch64Register.X4,
            AArch64Register.X5,
            AArch64Register.X6,
            AArch64Register.X7,
            AArch64Register.X8,
            AArch64Register.X9,
            AArch64Register.X10,
            AArch64Register.X11,
            AArch64Register.X12,
            AArch64Register.X13,
            AArch64Register.X14,
            AArch64Register.X15,
            AArch64Register.X16,
            AArch64Register.X17
        ),
        callerSavedFps = listOf(
            AArch64FpRegister.D0,
            AArch64FpRegister.D1,
            AArch64FpRegister.D2,
            AArch64FpRegister.D3,
            AArch64FpRegister.D4,
            AArch64FpRegister.D5,
            AArch64FpRegister.D6,
            AArch64FpRegister.D7,
            AArch64FpRegister.D16,
            AArch64FpRegister.D17,
            AArch64FpRegister.D18,
            AArch64FpRegister.D19,
            AArch64FpRegister.D20,
            AArch64FpRegister.D21,
            AArch64FpRegister.D22,
            AArch64FpRegister.D23,
            AArch64FpRegister.D24,
            AArch64FpRegister.D25,
            AArch64FpRegister.D26,
            AArch64FpRegister.D27,
            AArch64FpRegister.D28,
            AArch64FpRegister.D29,
            AArch64FpRegister.D30,
            AArch64FpRegister.D31
        ),
        pinnedContextReg = AArch64Register.X19
    )

    data object AndroidArm64Abi : AArch64Abi(
        name = "Android_ARM64",
        platformRegX18Reserved = true,
        argGprs = listOf(
            AArch64Register.X0,
            AArch64Register.X1,
            AArch64Register.X2,
            AArch64Register.X3,
            AArch64Register.X4,
            AArch64Register.X5,
            AArch64Register.X6,
            AArch64Register.X7
        ),
        argFps = listOf(
            AArch64FpRegister.D0,
            AArch64FpRegister.D1,
            AArch64FpRegister.D2,
            AArch64FpRegister.D3,
            AArch64FpRegister.D4,
            AArch64FpRegister.D5,
            AArch64FpRegister.D6,
            AArch64FpRegister.D7
        ),
        returnGpr = AArch64Register.X0,
        returnFp = AArch64FpRegister.D0,
        calleeSavedGprs = listOf(
            AArch64Register.X19,
            AArch64Register.X20,
            AArch64Register.X21,
            AArch64Register.X22,
            AArch64Register.X23,
            AArch64Register.X24,
            AArch64Register.X25,
            AArch64Register.X26,
            AArch64Register.X27,
            AArch64Register.X28,
            AArch64Register.X29,
            AArch64Register.X30
        ),
        calleeSavedFps = listOf(
            AArch64FpRegister.D8,
            AArch64FpRegister.D9,
            AArch64FpRegister.D10,
            AArch64FpRegister.D11,
            AArch64FpRegister.D12,
            AArch64FpRegister.D13,
            AArch64FpRegister.D14,
            AArch64FpRegister.D15
        ),
        callerSavedGprs = listOf(
            AArch64Register.X0,
            AArch64Register.X1,
            AArch64Register.X2,
            AArch64Register.X3,
            AArch64Register.X4,
            AArch64Register.X5,
            AArch64Register.X6,
            AArch64Register.X7,
            AArch64Register.X8,
            AArch64Register.X9,
            AArch64Register.X10,
            AArch64Register.X11,
            AArch64Register.X12,
            AArch64Register.X13,
            AArch64Register.X14,
            AArch64Register.X15,
            AArch64Register.X16,
            AArch64Register.X17
        ),
        callerSavedFps = listOf(
            AArch64FpRegister.D0,
            AArch64FpRegister.D1,
            AArch64FpRegister.D2,
            AArch64FpRegister.D3,
            AArch64FpRegister.D4,
            AArch64FpRegister.D5,
            AArch64FpRegister.D6,
            AArch64FpRegister.D7,
            AArch64FpRegister.D16,
            AArch64FpRegister.D17,
            AArch64FpRegister.D18,
            AArch64FpRegister.D19,
            AArch64FpRegister.D20,
            AArch64FpRegister.D21,
            AArch64FpRegister.D22,
            AArch64FpRegister.D23,
            AArch64FpRegister.D24,
            AArch64FpRegister.D25,
            AArch64FpRegister.D26,
            AArch64FpRegister.D27,
            AArch64FpRegister.D28,
            AArch64FpRegister.D29,
            AArch64FpRegister.D30,
            AArch64FpRegister.D31
        ),
        pinnedContextReg = AArch64Register.X19
    )

    data object AndroidArm32Abi : Arm32Abi(
        name = "Android_ARM32",
        platformRegR9Reserved = true,
        softFpCAbi = true,
        argGprs = listOf(
            Arm32Register.R0,
            Arm32Register.R1,
            Arm32Register.R2,
            Arm32Register.R3
        ),
        returnGprLo = Arm32Register.R0,
        returnGprHi = Arm32Register.R1,
        returnFp = Arm32FpRegister.D0,
        calleeSavedGprs = listOf(
            Arm32Register.R4,
            Arm32Register.R5,
            Arm32Register.R6,
            Arm32Register.R7,
            Arm32Register.R8,
            Arm32Register.R10,
            Arm32Register.R11,
            Arm32Register.LR
        ),
        calleeSavedFps = listOf(
            Arm32FpRegister.D8,
            Arm32FpRegister.D9,
            Arm32FpRegister.D10,
            Arm32FpRegister.D11,
            Arm32FpRegister.D12,
            Arm32FpRegister.D13,
            Arm32FpRegister.D14,
            Arm32FpRegister.D15
        ),
        callerSavedGprs = listOf(
            Arm32Register.R0,
            Arm32Register.R1,
            Arm32Register.R2,
            Arm32Register.R3,
            Arm32Register.R12
        ),
        callerSavedFps = listOf(
            Arm32FpRegister.D0,
            Arm32FpRegister.D1,
            Arm32FpRegister.D2,
            Arm32FpRegister.D3,
            Arm32FpRegister.D4,
            Arm32FpRegister.D5,
            Arm32FpRegister.D6,
            Arm32FpRegister.D7
        ),
        pinnedContextReg = Arm32Register.R10
    )

    data object AndroidX86Abi : X86Abi(
        name = "Android_X86",
        returnGprLo = X86_32Register.EAX,
        returnGprHi = X86_32Register.EDX,
        calleeSavedGprs = listOf(
            X86_32Register.EBX,
            X86_32Register.ESI,
            X86_32Register.EDI,
            X86_32Register.EBP
        ),
        callerSavedGprs = listOf(
            X86_32Register.EAX,
            X86_32Register.ECX,
            X86_32Register.EDX
        ),
        callerSavedXmms = X86_32XmmRegister.entries,
        pinnedContextReg = X86_32Register.ESI
    )
}
