package com.nexustools.jitdynamo.spi

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

internal actual class WeakIdentityMap<K : Any, V : Any> actual constructor() {
    private open class LookupKey<K : Any>(
        referent: K,
        val identityHash: Int = System.identityHashCode(referent)
    ) : WeakReference<K>(referent) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            val mine = get() ?: return false
            val theirs = when (other) {
                is LookupKey<*> -> other.get()
                is StoredKey<*> -> other.get()
                else -> return false
            } ?: return false
            return mine === theirs
        }

        override fun hashCode(): Int = identityHash
    }

    private class StoredKey<K : Any>(
        referent: K,
        queue: ReferenceQueue<K>,
        identityHash: Int = System.identityHashCode(referent)
    ) : WeakReference<K>(referent, queue) {
        val identityHash: Int = identityHash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            val mine = get() ?: return false
            val theirs = when (other) {
                is StoredKey<*> -> other.get()
                is LookupKey<*> -> other.get()
                else -> return false
            } ?: return false
            return mine === theirs
        }

        override fun hashCode(): Int = identityHash
    }

    private val lock = Any()
    private val queue = ReferenceQueue<K>()
    private val map = HashMap<Any, V>()

    private fun expungeStale() {
        while (true) {
            val stale = queue.poll() ?: break
            map.remove(stale)
        }
    }

    actual operator fun get(key: K): V? {
        synchronized(lock) {
            expungeStale()
            return map[LookupKey(key)]
        }
    }

    actual fun getOrPut(key: K, defaultValue: () -> V): V {
        synchronized(lock) {
            expungeStale()
            val lookup = LookupKey(key)
            map[lookup]?.let { return it }
            val created = defaultValue()
            map[StoredKey(key, queue, lookup.identityHash)] = created
            return created
        }
    }
}
