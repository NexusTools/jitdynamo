package com.nexustools.jitdynamo.interpreter

import platform.posix.pthread_self

internal actual fun currentInterpreterNativeThreadId(): Long =
    pthread_self().toLong()
