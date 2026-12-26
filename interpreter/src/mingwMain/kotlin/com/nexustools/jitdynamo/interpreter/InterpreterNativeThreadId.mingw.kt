package com.nexustools.jitdynamo.interpreter

import platform.windows.GetCurrentThreadId

internal actual fun currentInterpreterNativeThreadId(): Long =
    GetCurrentThreadId().toLong()
