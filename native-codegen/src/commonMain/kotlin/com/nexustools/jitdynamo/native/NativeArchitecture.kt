package com.nexustools.jitdynamo.native

/**
 * Target CPU architecture supported by the Native JIT codegen backend.
 */
enum class NativeArchitecture {
    X86_64,
    AArch64,
    Arm32,
    X86;

    companion object {
        fun currentHost(): NativeArchitecture = currentHostArchitecture()

        fun defaultAbiFor(architecture: NativeArchitecture): NativeCallingConvention =
            defaultHostAbi(architecture)

        fun fromAndroidAbi(abiName: String): NativeArchitecture? = when (abiName.trim().lowercase()) {
            "arm64-v8a", "aarch64" -> AArch64
            "x86_64", "amd64" -> X86_64
            "armeabi-v7a", "armeabi", "arm" -> Arm32
            "x86", "i386", "i686" -> X86
            else -> null
        }

        fun androidAbiFor(architecture: NativeArchitecture): NativeCallingConvention = when (architecture) {
            AArch64 -> NativeCallingConvention.AndroidArm64Abi
            X86_64 -> NativeCallingConvention.SysVAmd64Abi
            Arm32 -> NativeCallingConvention.AndroidArm32Abi
            X86 -> NativeCallingConvention.AndroidX86Abi
        }
    }
}

internal expect fun currentHostArchitecture(): NativeArchitecture

internal expect fun defaultHostAbi(architecture: NativeArchitecture): NativeCallingConvention
