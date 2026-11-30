package com.nexustools.jitdynamo.native

/**
 * Target CPU architecture supported by the Desktop Native JIT backend.
 */
enum class NativeArchitecture {
    X86_64,
    AArch64;

    companion object {
        fun currentHost(): NativeArchitecture = currentHostArchitecture()

        fun defaultAbiFor(architecture: NativeArchitecture): NativeCallingConvention =
            defaultHostAbi(architecture)
    }
}

internal expect fun currentHostArchitecture(): NativeArchitecture

internal expect fun defaultHostAbi(architecture: NativeArchitecture): NativeCallingConvention

internal expect fun yieldNativeThread()
