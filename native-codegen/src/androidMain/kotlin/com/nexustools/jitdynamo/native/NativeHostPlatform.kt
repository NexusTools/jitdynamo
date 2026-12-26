package com.nexustools.jitdynamo.native

internal actual fun currentHostArchitecture(): NativeArchitecture {
    val rawArch = (System.getProperty("os.arch") ?: "").trim().lowercase()
    return when {
        rawArch == "aarch64" || rawArch == "arm64" -> NativeArchitecture.AArch64
        rawArch == "x86_64" || rawArch == "amd64" || rawArch == "x64" -> NativeArchitecture.X86_64
        rawArch == "x86" || rawArch == "i386" || rawArch == "i486" || rawArch == "i586" || rawArch == "i686" ->
            NativeArchitecture.X86
        rawArch.startsWith("arm") -> NativeArchitecture.Arm32
        else -> throw UnsupportedOperationException("Unsupported Android host CPU architecture: $rawArch")
    }
}

internal actual fun defaultHostAbi(architecture: NativeArchitecture): NativeCallingConvention =
    NativeArchitecture.androidAbiFor(architecture)
