package com.nexustools.jitdynamo.native

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
internal expect fun flushLinuxInstructionCache(start: COpaquePointer, sizeBytes: Int)
