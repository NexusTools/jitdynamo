@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nexustools.jitdynamo.interpreter

import kotlinx.cinterop.toLong
import platform.posix.pthread_self

internal actual fun currentInterpreterNativeThreadId(): Long =
    pthread_self()?.rawValue?.toLong() ?: 0L
