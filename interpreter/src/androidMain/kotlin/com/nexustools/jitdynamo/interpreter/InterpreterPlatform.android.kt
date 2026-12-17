package com.nexustools.jitdynamo.interpreter

import java.util.concurrent.ConcurrentHashMap

internal actual fun isNonCatchableFatal(t: Throwable): Boolean {
    if (t is VirtualMachineError || t is ThreadDeath || t is LinkageError) return true
    if (t is Error && t !is AssertionError) return true
    var cls: Class<*>? = t::class.java
    while (cls != null) {
        val name = cls.name
        if (name == "kotlinx.coroutines.CancellationException" ||
            name == "java.util.concurrent.CancellationException" ||
            name == "kotlinx.coroutines.JobCancellationException" ||
            name == "kotlinx.coroutines.TimeoutCancellationException"
        ) {
            return true
        }
        cls = cls.superclass
    }
    return false
}

internal actual class InterpreterThreadLocal<T : Any> actual constructor(
    private val initialValue: () -> T
) {
    private val tl: ThreadLocal<T> = ThreadLocal.withInitial { initialValue() }

    actual fun get(): T = tl.get()

    actual fun removeCurrent() {
        tl.remove()
    }
}

internal actual class InterpreterConcurrentMap<K : Any, V : Any> actual constructor() {
    private val backing = ConcurrentHashMap<K, V>()

    actual operator fun get(key: K): V? = backing[key]

    actual operator fun set(key: K, value: V) {
        backing[key] = value
    }

    actual fun putIfAbsent(key: K, value: V): V? = backing.putIfAbsent(key, value)

    actual fun remove(key: K): V? = backing.remove(key)

    actual fun removeIfSame(key: K, expected: V): Boolean = backing.remove(key, expected)

    actual fun clear() {
        backing.clear()
    }
}
