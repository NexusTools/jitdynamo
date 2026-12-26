package com.nexustools.jitdynamo.plugin

import kotlin.concurrent.AtomicInt

actual class PluginInvocationGate {
    private val closedFlag = AtomicInt(0)
    private val inFlight = AtomicInt(0)

    actual val isClosed: Boolean
        get() = closedFlag.value != 0

    actual val inFlightCount: Int
        get() = inFlight.value

    actual fun tryEnter(): Boolean {
        if (closedFlag.value != 0) return false
        inFlight.incrementAndGet()
        if (closedFlag.value != 0) {
            inFlight.decrementAndGet()
            return false
        }
        return true
    }

    actual fun exit() {
        val next = inFlight.decrementAndGet()
        if (next < 0) {
            inFlight.value = 0
        }
    }

    actual fun closeAndAwaitDrain() {
        closedFlag.value = 1
        while (inFlight.value > 0) {
            // Drain active native calls before tearing down arenas/modules.
        }
    }
}
