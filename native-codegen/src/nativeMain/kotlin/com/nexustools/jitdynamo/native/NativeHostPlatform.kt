package com.nexustools.jitdynamo.native

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.CpuArchitecture
import kotlin.native.OsFamily
import kotlin.native.Platform

@OptIn(ExperimentalNativeApi::class)
internal actual fun currentHostArchitecture(): NativeArchitecture = when (Platform.cpuArchitecture) {
    CpuArchitecture.X64 -> NativeArchitecture.X86_64
    CpuArchitecture.ARM64 -> NativeArchitecture.AArch64
    CpuArchitecture.ARM32 -> NativeArchitecture.Arm32
    CpuArchitecture.X86 -> NativeArchitecture.X86
    else -> throw UnsupportedOperationException("Unsupported host CPU architecture: ${Platform.cpuArchitecture}")
}

@OptIn(ExperimentalNativeApi::class)
internal actual fun defaultHostAbi(architecture: NativeArchitecture): NativeCallingConvention = when (architecture) {
    NativeArchitecture.X86_64 -> when (Platform.osFamily) {
        OsFamily.WINDOWS -> NativeCallingConvention.Win64Abi
        else -> NativeCallingConvention.SysVAmd64Abi
    }
    NativeArchitecture.AArch64 -> when (Platform.osFamily) {
        OsFamily.MACOSX -> NativeCallingConvention.DarwinArm64Abi
        OsFamily.ANDROID -> NativeCallingConvention.AndroidArm64Abi
        else -> NativeCallingConvention.Aapcs64Abi
    }
    NativeArchitecture.Arm32 -> NativeCallingConvention.AndroidArm32Abi
    NativeArchitecture.X86 -> NativeCallingConvention.AndroidX86Abi
}
