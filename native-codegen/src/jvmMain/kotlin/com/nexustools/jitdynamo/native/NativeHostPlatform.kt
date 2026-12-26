package com.nexustools.jitdynamo.native

internal actual fun currentHostArchitecture(): NativeArchitecture {
    val rawArch = (System.getProperty("os.arch") ?: "").trim().lowercase()
    return when {
        rawArch == "aarch64" || rawArch == "arm64" -> NativeArchitecture.AArch64
        rawArch == "x86_64" || rawArch == "amd64" || rawArch == "x64" -> NativeArchitecture.X86_64
        rawArch == "x86" || rawArch == "i386" || rawArch == "i486" || rawArch == "i586" || rawArch == "i686" ->
            NativeArchitecture.X86
        rawArch.startsWith("arm") -> NativeArchitecture.Arm32
        else -> throw UnsupportedOperationException("Unsupported JVM host CPU architecture: $rawArch")
    }
}

internal actual fun defaultHostAbi(architecture: NativeArchitecture): NativeCallingConvention {
    val osName = (System.getProperty("os.name") ?: "").trim().lowercase()
    val vmName = (System.getProperty("java.vm.name") ?: "").trim().lowercase()
    val runtimeName = (System.getProperty("java.runtime.name") ?: "").trim().lowercase()
    val isAndroid = "android" in osName || "dalvik" in vmName || "android" in runtimeName
    if (isAndroid) {
        return NativeArchitecture.androidAbiFor(architecture)
    }
    return when (architecture) {
        NativeArchitecture.X86_64 -> if ("win" in osName) {
            NativeCallingConvention.Win64Abi
        } else {
            NativeCallingConvention.SysVAmd64Abi
        }
        NativeArchitecture.AArch64 -> if ("mac" in osName || "darwin" in osName) {
            NativeCallingConvention.DarwinArm64Abi
        } else {
            NativeCallingConvention.Aapcs64Abi
        }
        NativeArchitecture.Arm32 -> NativeCallingConvention.AndroidArm32Abi
        NativeArchitecture.X86 -> NativeCallingConvention.AndroidX86Abi
    }
}
