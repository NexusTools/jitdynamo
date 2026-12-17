package com.nexustools.jitdynamo.spi

internal actual class WeakIdentityMap<K : Any, V : Any> actual constructor() {
    private class IdentityEntry<K : Any, V : Any>(
        val key: K,
        val value: V
    )

    private val entries = ArrayList<IdentityEntry<K, V>>()

    actual operator fun get(key: K): V? {
        for (i in 0 until entries.size) {
            val entry = entries[i]
            if (entry.key === key) return entry.value
        }
        return null
    }

    actual fun getOrPut(key: K, defaultValue: () -> V): V {
        for (i in 0 until entries.size) {
            val entry = entries[i]
            if (entry.key === key) return entry.value
        }
        val created = defaultValue()
        entries.add(IdentityEntry(key, created))
        return created
    }
}
