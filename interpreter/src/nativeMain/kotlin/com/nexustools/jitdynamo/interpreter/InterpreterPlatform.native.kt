@file:OptIn(ExperimentalAtomicApi::class, ExperimentalNativeApi::class)

package com.nexustools.jitdynamo.interpreter

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference

internal actual fun isNonCatchableFatal(t: Throwable): Boolean {
    if (t is Error && t !is AssertionError) return true
    val fqName = t::class.qualifiedName
    return fqName == "kotlinx.coroutines.CancellationException" ||
        fqName == "kotlin.coroutines.cancellation.CancellationException" ||
        fqName == "kotlinx.coroutines.JobCancellationException" ||
        fqName == "kotlinx.coroutines.TimeoutCancellationException"
}

internal expect fun currentInterpreterNativeThreadId(): Long

private class NativeThreadLocalSlot(
    val ownerRef: WeakReference<InterpreterThreadLocal<*>>,
    val value: Any
)

private object NativeThreadLocalStore {
    private val threadSlots = AtomicReference<Map<Long, ArrayList<NativeThreadLocalSlot>>>(emptyMap())

    fun currentSlots(): ArrayList<NativeThreadLocalSlot> {
        val threadId = currentInterpreterNativeThreadId()
        threadSlots.load()[threadId]?.let { return it }
        val fresh = ArrayList<NativeThreadLocalSlot>()
        while (true) {
            val current = threadSlots.load()
            current[threadId]?.let { return it }
            val next = HashMap(current)
            next[threadId] = fresh
            if (threadSlots.compareAndSet(current, next)) return fresh
        }
    }
}

internal actual class InterpreterThreadLocal<T : Any> actual constructor(
    private val initialValue: () -> T
) {
    @Suppress("UNCHECKED_CAST")
    actual fun get(): T {
        val slots = NativeThreadLocalStore.currentSlots()
        var writeIdx = 0
        var found: T? = null
        for (i in 0 until slots.size) {
            val slot = slots[i]
            val owner = slot.ownerRef.get()
            if (owner != null) {
                if (writeIdx != i) slots[writeIdx] = slot
                writeIdx++
                if (owner === this) {
                    found = slot.value as T
                }
            }
        }
        while (slots.size > writeIdx) {
            slots.removeAt(slots.lastIndex)
        }
        if (found != null) return found
        val created = initialValue()
        slots.add(NativeThreadLocalSlot(WeakReference(this), created))
        return created
    }

    actual fun removeCurrent() {
        val slots = NativeThreadLocalStore.currentSlots()
        var i = slots.lastIndex
        while (i >= 0) {
            val owner = slots[i].ownerRef.get()
            if (owner == null || owner === this) {
                slots.removeAt(i)
            }
            i--
        }
    }
}

@kotlin.native.concurrent.ThreadLocal
private object InterpreterLockThreadToken {
    val token = Any()
}

private class InterpreterReentrantSpinLock {
    private val owner = AtomicReference<Any?>(null)
    private var depth = 0

    inline fun <T> withLock(block: () -> T): T {
        val self = InterpreterLockThreadToken.token
        if (owner.load() === self) {
            depth++
            return try {
                block()
            } finally {
                depth--
            }
        }
        while (!owner.compareAndSet(null, self)) {
            // brief spin until lock released
        }
        depth = 1
        return try {
            block()
        } finally {
            depth = 0
            owner.store(null)
        }
    }
}

internal actual class InterpreterConcurrentMap<K : Any, V : Any> actual constructor() {
    private val lock = InterpreterReentrantSpinLock()
    private val backing = LinkedHashMap<K, V>()

    actual operator fun get(key: K): V? = lock.withLock { backing[key] }

    actual operator fun set(key: K, value: V) {
        lock.withLock { backing[key] = value }
    }

    actual fun putIfAbsent(key: K, value: V): V? = lock.withLock {
        val existing = backing[key]
        if (existing != null) {
            existing
        } else {
            backing[key] = value
            null
        }
    }

    actual fun remove(key: K): V? = lock.withLock { backing.remove(key) }

    actual fun removeIfSame(key: K, expected: V): Boolean = lock.withLock {
        if (backing[key] !== expected) {
            false
        } else {
            backing.remove(key)
            true
        }
    }

    actual fun clear() {
        lock.withLock { backing.clear() }
    }
}
