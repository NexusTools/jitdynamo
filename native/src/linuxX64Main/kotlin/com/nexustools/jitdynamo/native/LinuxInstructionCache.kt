package com.nexustools.jitdynamo.native

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
internal actual fun flushLinuxInstructionCache(start: COpaquePointer, sizeBytes: Int) {
    // x86_64 maintains hardware instruction/data cache coherency for self-modifying/JIT pages.
}
