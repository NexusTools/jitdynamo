package com.nexustools.jitdynamo.native

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.CpuArchitecture
import kotlin.native.OsFamily
import kotlin.native.Platform

@OptIn(ExperimentalNativeApi::class)
internal actual fun currentHostArchitecture(): NativeArchitecture = when (Platform.cpuArchitecture) {
    CpuArchitecture.X64 -> NativeArchitecture.X86_64
    CpuArchitecture.ARM64 -> NativeArchitecture.AArch64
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
        else -> NativeCallingConvention.Aapcs64Abi
    }
}
