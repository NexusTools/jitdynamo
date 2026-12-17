@file:OptIn(ExperimentalAtomicApi::class, ExperimentalNativeApi::class)

package com.nexustools.jitdynamo.interpreter

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.ref.WeakReference

internal actual fun isNonCatchableFatal(t: Throwable): Boolean {
    if (t is Error && t !is AssertionError) return true
    val fqName = t::class.qualifiedName
    return fqName == "kotlinx.coroutines.CancellationException" ||
        fqName == "kotlin.coroutines.cancellation.CancellationException" ||
        fqName == "kotlinx.coroutines.JobCancellationException" ||
        fqName == "kotlinx.coroutines.TimeoutCancellationException"
}

private class NativeThreadLocalSlot(
    val ownerRef: WeakReference<InterpreterThreadLocal<*>>,
    val value: Any
)

@ThreadLocal
private object NativeThreadLocalStore {
    val slots = ArrayList<NativeThreadLocalSlot>()
}

internal actual class InterpreterThreadLocal<T : Any> actual constructor(
    private val initialValue: () -> T
) {
    @Suppress("UNCHECKED_CAST")
    actual fun get(): T {
        val slots = NativeThreadLocalStore.slots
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
        val slots = NativeThreadLocalStore.slots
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

internal actual class InterpreterConcurrentMap<K : Any, V : Any> actual constructor() {
    private val mapRef = AtomicReference<Map<K, V>>(emptyMap())

    actual operator fun get(key: K): V? = mapRef.load()[key]

    actual operator fun set(key: K, value: V) {
        while (true) {
            val current = mapRef.load()
            val next = LinkedHashMap(current)
            next[key] = value
            if (mapRef.compareAndSet(current, next)) return
        }
    }

    actual fun putIfAbsent(key: K, value: V): V? {
        while (true) {
            val current = mapRef.load()
            val existing = current[key]
            if (existing != null) return existing
            val next = LinkedHashMap(current)
            next[key] = value
            if (mapRef.compareAndSet(current, next)) return null
        }
    }

    actual fun remove(key: K): V? {
        while (true) {
            val current = mapRef.load()
            val prev = current[key] ?: return null
            val next = LinkedHashMap(current)
            next.remove(key)
            if (mapRef.compareAndSet(current, next)) return prev
        }
    }

    actual fun removeIfSame(key: K, expected: V): Boolean {
        while (true) {
            val current = mapRef.load()
            val existing = current[key]
            if (existing !== expected) return false
            val next = LinkedHashMap(current)
            next.remove(key)
            if (mapRef.compareAndSet(current, next)) return true
        }
    }

    actual fun clear() {
        mapRef.store(emptyMap())
    }
}
