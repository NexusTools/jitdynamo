@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.spi

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private object SpiLockThreadToken {
    val token = Any()
}

private class SpiReentrantSpinLock {
    private val owner = AtomicReference<Any?>(null)
    private var depth = 0

    inline fun <T> withLock(block: () -> T): T {
        val self = SpiLockThreadToken.token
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

internal actual class ConcurrentMutableMap<K, V> actual constructor() : MutableMap<K, V> {
    private val lock = SpiReentrantSpinLock()
    private val backing = LinkedHashMap<K, V>()

    override val size: Int
        get() = lock.withLock { backing.size }

    override fun isEmpty(): Boolean = lock.withLock { backing.isEmpty() }

    override fun containsKey(key: K): Boolean = lock.withLock { backing.containsKey(key) }

    override fun containsValue(value: V): Boolean = lock.withLock { backing.containsValue(value) }

    override fun get(key: K): V? = lock.withLock { backing[key] }

    override fun put(key: K, value: V): V? = lock.withLock { backing.put(key, value) }

    override fun remove(key: K): V? = lock.withLock { backing.remove(key) }

    override fun putAll(from: Map<out K, V>) {
        if (from.isEmpty()) return
        lock.withLock { backing.putAll(from) }
    }

    override fun clear() {
        lock.withLock { backing.clear() }
    }

    override val keys: MutableSet<K>
        get() = KeysView()

    override val values: MutableCollection<V>
        get() = ValuesView()

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = EntriesView()

    private inner class EntriesView : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
        override val size: Int get() = lock.withLock { backing.size }

        override fun add(element: MutableMap.MutableEntry<K, V>): Boolean {
            put(element.key, element.value)
            return true
        }

        override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
            val snapshotIter = lock.withLock {
                backing.entries.map { it.key to it.value }
            }.iterator()
            return object : MutableIterator<MutableMap.MutableEntry<K, V>> {
                private var lastKey: K? = null
                private var hasLast = false

                override fun hasNext(): Boolean = snapshotIter.hasNext()

                override fun next(): MutableMap.MutableEntry<K, V> {
                    val e = snapshotIter.next()
                    lastKey = e.first
                    hasLast = true
                    return object : MutableMap.MutableEntry<K, V> {
                        override val key: K get() = e.first
                        override val value: V get() = e.second
                        override fun setValue(newValue: V): V =
                            put(e.first, newValue) ?: e.second
                    }
                }

                @Suppress("UNCHECKED_CAST")
                override fun remove() {
                    if (!hasLast) throw IllegalStateException("No current entry to remove")
                    hasLast = false
                    this@ConcurrentMutableMap.remove(lastKey as K)
                }
            }
        }
    }

    private inner class KeysView : AbstractMutableSet<K>() {
        override val size: Int get() = lock.withLock { backing.size }
        override fun contains(element: K): Boolean = containsKey(element)
        override fun remove(element: K): Boolean = this@ConcurrentMutableMap.remove(element) != null
        override fun clear() = this@ConcurrentMutableMap.clear()
        override fun add(element: K): Boolean = throw UnsupportedOperationException("Cannot add to keys set")
        override fun iterator(): MutableIterator<K> {
            val snapshotIter = lock.withLock { backing.keys.toList() }.iterator()
            return object : MutableIterator<K> {
                private var lastKey: K? = null
                private var hasLast = false
                override fun hasNext(): Boolean = snapshotIter.hasNext()
                override fun next(): K {
                    val k = snapshotIter.next()
                    lastKey = k
                    hasLast = true
                    return k
                }
                @Suppress("UNCHECKED_CAST")
                override fun remove() {
                    if (!hasLast) throw IllegalStateException("No current key to remove")
                    hasLast = false
                    this@ConcurrentMutableMap.remove(lastKey as K)
                }
            }
        }
    }

    private inner class ValuesView : AbstractMutableCollection<V>() {
        override val size: Int get() = lock.withLock { backing.size }
        override fun contains(element: V): Boolean = containsValue(element)
        override fun clear() = this@ConcurrentMutableMap.clear()
        override fun add(element: V): Boolean = throw UnsupportedOperationException("Cannot add to values collection")
        override fun iterator(): MutableIterator<V> {
            val snapshotIter = lock.withLock { backing.values.toList() }.iterator()
            return object : MutableIterator<V> {
                override fun hasNext(): Boolean = snapshotIter.hasNext()
                override fun next(): V = snapshotIter.next()
                override fun remove() = throw UnsupportedOperationException("Remove via values view not supported")
            }
        }
    }
}
