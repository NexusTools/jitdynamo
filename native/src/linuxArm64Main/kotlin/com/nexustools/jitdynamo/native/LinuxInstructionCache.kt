package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.native.cinterop.dynamo_clear_icache
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret

@OptIn(ExperimentalForeignApi::class)
internal actual fun flushLinuxInstructionCache(start: COpaquePointer, sizeBytes: Int) {
    val end = start.reinterpret<ByteVar>() + sizeBytes
    dynamo_clear_icache(start, end)
}
