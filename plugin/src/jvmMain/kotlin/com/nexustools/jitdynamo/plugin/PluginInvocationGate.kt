package com.nexustools.jitdynamo.plugin

actual class PluginInvocationGate {
    private val lock = Object()
    private var closed: Boolean = false
    private var inFlight: Int = 0

    actual val isClosed: Boolean
        get() = synchronized(lock) { closed }

    actual val inFlightCount: Int
        get() = synchronized(lock) { inFlight }

    actual fun tryEnter(): Boolean = synchronized(lock) {
        if (closed) return false
        inFlight++
        true
    }

    actual fun exit() {
        synchronized(lock) {
            inFlight--
            if (inFlight <= 0) {
                inFlight = 0
                if (closed) {
                    lock.notifyAll()
                }
            }
        }
    }

    actual fun closeAndAwaitDrain() {
        var interrupted = false
        synchronized(lock) {
            closed = true
            while (inFlight > 0) {
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }
}
