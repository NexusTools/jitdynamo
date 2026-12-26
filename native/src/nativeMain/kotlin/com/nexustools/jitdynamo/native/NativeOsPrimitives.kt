package com.nexustools.jitdynamo.native

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
internal expect fun osAllocWritablePages(sizeBytes: Int): COpaquePointer

@OptIn(ExperimentalForeignApi::class)
internal expect fun osWriteUnsealedPages(basePtr: COpaquePointer, offset: Int, code: ByteArray)

@OptIn(ExperimentalForeignApi::class)
internal expect fun osSealExecutablePages(
    basePtr: COpaquePointer,
    offset: Int,
    code: ByteArray,
    sizeBytes: Int,
    initialMapOrAlloc: Boolean
)

@OptIn(ExperimentalForeignApi::class)
internal expect fun osFreeExecutablePages(basePtr: COpaquePointer, sizeBytes: Int)

internal expect val osSupportsConcurrentSliceAppend: Boolean

internal expect fun osCurrentThreadId(): Long
