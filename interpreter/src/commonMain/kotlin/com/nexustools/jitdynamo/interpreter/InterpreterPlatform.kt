package com.nexustools.jitdynamo.interpreter

internal expect fun isNonCatchableFatal(t: Throwable): Boolean

internal expect class InterpreterThreadLocal<T : Any>(initialValue: () -> T) {
    fun get(): T
    fun removeCurrent()
}

internal expect class InterpreterConcurrentMap<K : Any, V : Any>() {
    operator fun get(key: K): V?
    operator fun set(key: K, value: V)
    fun putIfAbsent(key: K, value: V): V?
    fun remove(key: K): V?
    fun removeIfSame(key: K, expected: V): Boolean
    fun clear()
}
