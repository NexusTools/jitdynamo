package com.nexustools.jitdynamo.native

/**
 * Non-recursive OS mutex + condition variable synchronization primitive.
 */
internal expect class NativeConditionLock() : AutoCloseable {
    fun lock()
    fun unlock()
    fun wait()
    fun signalAll()
    inline fun <T> withLock(block: () -> T): T
    override fun close()
}
