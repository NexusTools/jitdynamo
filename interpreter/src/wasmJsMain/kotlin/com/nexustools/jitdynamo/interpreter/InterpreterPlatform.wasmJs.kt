package com.nexustools.jitdynamo.interpreter

internal actual fun isNonCatchableFatal(t: Throwable): Boolean {
    if (t is Error && t !is AssertionError) return true
    val fqName = t::class.qualifiedName
    return fqName == "kotlinx.coroutines.CancellationException" ||
        fqName == "kotlin.coroutines.cancellation.CancellationException" ||
        fqName == "kotlinx.coroutines.JobCancellationException" ||
        fqName == "kotlinx.coroutines.TimeoutCancellationException"
}

internal actual class InterpreterThreadLocal<T : Any> actual constructor(
    private val initialValue: () -> T
) {
    private var cached: T? = null

    actual fun get(): T {
        val current = cached
        if (current != null) return current
        val created = initialValue()
        cached = created
        return created
    }

    actual fun removeCurrent() {
        cached = null
    }
}

internal actual class InterpreterConcurrentMap<K : Any, V : Any> actual constructor() {
    private val backing = LinkedHashMap<K, V>()

    actual operator fun get(key: K): V? = backing[key]

    actual operator fun set(key: K, value: V) {
        backing[key] = value
    }

    actual fun putIfAbsent(key: K, value: V): V? {
        val existing = backing[key]
        if (existing != null) return existing
        backing[key] = value
        return null
    }

    actual fun remove(key: K): V? = backing.remove(key)

    actual fun removeIfSame(key: K, expected: V): Boolean {
        if (backing[key] !== expected) return false
        backing.remove(key)
        return true
    }

    actual fun clear() {
        backing.clear()
    }
}
