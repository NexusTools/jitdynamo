package com.nexustools.jitdynamo.native

/**
 * 32-bit IA-32 (x86) general-purpose registers with hardware encoding indices (0..7).
 */
internal enum class X86_32Register(val code: Int) {
    EAX(0),
    ECX(1),
    EDX(2),
    EBX(3),
    ESP(4),
    EBP(5),
    ESI(6),
    EDI(7);

    val hasLowByteEncoding: Boolean
        get() = code < 4
}
