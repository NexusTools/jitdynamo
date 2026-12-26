package com.nexustools.jitdynamo.plugin

/**
 * Coordinates safe concurrent entry and drain-on-close for plugin invocations.
 */
expect class PluginInvocationGate() {
    val isClosed: Boolean
    val inFlightCount: Int

    fun tryEnter(): Boolean

    fun exit()

    fun closeAndAwaitDrain()
}
