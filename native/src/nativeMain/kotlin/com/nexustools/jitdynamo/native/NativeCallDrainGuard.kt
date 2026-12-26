@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.spi.DynamoException
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private class ThreadFrameStack {
    private var ids = LongArray(16)
    private var size = 0

    fun depthOf(id: Long): Int {
        var count = 0
        for (i in 0 until size) {
            if (ids[i] == id) count++
        }
        return count
    }

    fun push(id: Long) {
        if (size == ids.size) {
            ids = ids.copyOf(ids.size * 2)
        }
        ids[size++] = id
    }

    fun pop() {
        if (size > 0) size--
    }
}

private object NativeActiveFrameStack {
    private val stacks = AtomicReference<Map<Long, ThreadFrameStack>>(emptyMap())

    private fun current(): ThreadFrameStack {
        val threadId = osCurrentThreadId()
        stacks.load()[threadId]?.let { return it }
        val fresh = ThreadFrameStack()
        while (true) {
            val existing = stacks.load()
            existing[threadId]?.let { return it }
            val next = HashMap(existing)
            next[threadId] = fresh
            if (stacks.compareAndSet(existing, next)) return fresh
        }
    }

    fun depthOf(id: Long): Int = current().depthOf(id)

    fun push(id: Long) = current().push(id)

    fun pop() = current().pop()
}

/**
 * Lock-free fast-path call-frame guard paired with OS-condvar drain and per-thread re-entrant
 * close deferral so active JIT frames never deadlock or suffer use-after-free during [close].
 */
internal class NativeCallDrainGuard {
    private val instanceId = nextGuardId.fetchAndAdd(1) + 1L
    private val state = AtomicLong(0L)
    private val reclaimed = AtomicInt(0)
    private val lock = NativeConditionLock()
    private var reclaimDeferredToExit = false

    val isClosed: Boolean
        get() = (state.load() and CLOSED_BIT) != 0L

    val isActiveOnCurrentThread: Boolean
        get() = NativeActiveFrameStack.depthOf(instanceId) > 0

    fun enterFrame(closedMessage: String) {
        val alreadyInFrame = NativeActiveFrameStack.depthOf(instanceId) > 0
        while (true) {
            val s = state.load()
            if ((s and CLOSED_BIT) != 0L && !alreadyInFrame) {
                throw DynamoException(null, closedMessage)
            }
            if (state.compareAndSet(s, s + 1L)) {
                NativeActiveFrameStack.push(instanceId)
                return
            }
        }
    }

    fun exitFrame(onReclaim: () -> Unit) {
        NativeActiveFrameStack.pop()
        while (true) {
            val s = state.load()
            if ((s and CLOSED_BIT) == 0L) {
                if (state.compareAndSet(s, s - 1L)) return
            } else {
                break
            }
        }
        var shouldReclaim = false
        lock.withLock {
            val after = state.fetchAndAdd(-1L) - 1L
            val inFlight = after and IN_FLIGHT_MASK
            if (inFlight == 0L) {
                lock.signalAll()
                if (reclaimDeferredToExit && reclaimed.compareAndSet(0, 1)) {
                    shouldReclaim = true
                }
            }
        }
        if (shouldReclaim) {
            try {
                onReclaim()
            } finally {
                lock.close()
            }
        }
    }

    fun close(onBeforeWait: () -> Unit = {}, onReclaim: () -> Unit) {
        while (true) {
            val prev = state.load()
            if ((prev and CLOSED_BIT) != 0L) return
            if (state.compareAndSet(prev, prev or CLOSED_BIT)) break
        }
        onBeforeWait()
        var shouldReclaim = false
        lock.withLock {
            if (NativeActiveFrameStack.depthOf(instanceId) > 0) {
                // Re-entrant close from inside an active call on this thread: defer reclamation to unwind.
                reclaimDeferredToExit = true
                return@withLock
            }
            while ((state.load() and IN_FLIGHT_MASK) != 0L) {
                lock.wait()
            }
            if ((state.load() and IN_FLIGHT_MASK) == 0L && reclaimed.compareAndSet(0, 1)) {
                shouldReclaim = true
            }
        }
        if (shouldReclaim) {
            try {
                onReclaim()
            } finally {
                lock.close()
            }
        }
    }

    private companion object {
        const val CLOSED_BIT: Long = 1L shl 62
        const val IN_FLIGHT_MASK: Long = CLOSED_BIT - 1L
        val nextGuardId = AtomicLong(0L)
    }
}
