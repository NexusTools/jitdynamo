package com.nexustools.jitdynamo.plugin

actual class PluginInvocationGate {
    private var closed: Boolean = false
    private var inFlight: Int = 0

    actual val isClosed: Boolean
        get() = closed

    actual val inFlightCount: Int
        get() = inFlight

    actual fun tryEnter(): Boolean {
        if (closed) return false
        inFlight++
        return true
    }

    actual fun exit() {
        if (inFlight > 0) {
            inFlight--
        }
    }

    actual fun closeAndAwaitDrain() {
        closed = true
    }
}
