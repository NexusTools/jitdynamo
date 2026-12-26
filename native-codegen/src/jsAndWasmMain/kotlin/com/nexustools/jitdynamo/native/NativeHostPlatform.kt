package com.nexustools.jitdynamo.native

internal actual fun currentHostArchitecture(): NativeArchitecture = NativeArchitecture.X86_64

internal actual fun defaultHostAbi(architecture: NativeArchitecture): NativeCallingConvention = when (architecture) {
    NativeArchitecture.X86_64 -> NativeCallingConvention.SysVAmd64Abi
    NativeArchitecture.AArch64 -> NativeCallingConvention.Aapcs64Abi
    NativeArchitecture.Arm32 -> NativeCallingConvention.AndroidArm32Abi
    NativeArchitecture.X86 -> NativeCallingConvention.AndroidX86Abi
}
