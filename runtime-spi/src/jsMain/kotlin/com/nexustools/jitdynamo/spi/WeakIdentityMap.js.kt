package com.nexustools.jitdynamo.spi

@JsName("WeakMap")
private external class JsWeakMap {
    fun get(key: dynamic): Any?
    fun set(key: dynamic, value: Any?)
}

private fun isJsWeakMapKey(key: Any): Boolean =
    js("typeof key === 'object' || typeof key === 'function'") as Boolean

internal actual class WeakIdentityMap<K : Any, V : Any> actual constructor() {
    private val weakMap = JsWeakMap()
    private val primitiveFallback = HashMap<K, V>()

    @Suppress("UNCHECKED_CAST")
    actual operator fun get(key: K): V? {
        if (key is Long || key is Char || !isJsWeakMapKey(key)) {
            return primitiveFallback[key]
        }
        return weakMap.get(key) as V?
    }

    @Suppress("UNCHECKED_CAST")
    actual fun getOrPut(key: K, defaultValue: () -> V): V {
        if (key is Long || key is Char || !isJsWeakMapKey(key)) {
            return primitiveFallback.getOrPut(key, defaultValue)
        }
        val existing = weakMap.get(key) as V?
        if (existing != null) return existing
        val created = defaultValue()
        weakMap.set(key, created)
        return created
    }
}
