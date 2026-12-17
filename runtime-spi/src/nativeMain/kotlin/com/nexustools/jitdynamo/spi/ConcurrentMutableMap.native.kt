@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.spi

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal actual class ConcurrentMutableMap<K, V> actual constructor() : MutableMap<K, V> {
    private val mapRef = AtomicReference<Map<K, V>>(emptyMap())

    override val size: Int
        get() = mapRef.load().size

    override fun isEmpty(): Boolean = mapRef.load().isEmpty()

    override fun containsKey(key: K): Boolean = mapRef.load().containsKey(key)

    override fun containsValue(value: V): Boolean = mapRef.load().containsValue(value)

    override fun get(key: K): V? = mapRef.load()[key]

    override fun put(key: K, value: V): V? {
        while (true) {
            val current = mapRef.load()
            val prev = current[key]
            val next = LinkedHashMap(current)
            next[key] = value
            if (mapRef.compareAndSet(current, next)) return prev
        }
    }

    override fun remove(key: K): V? {
        while (true) {
            val current = mapRef.load()
            if (!current.containsKey(key)) return null
            val prev = current[key]
            val next = LinkedHashMap(current)
            next.remove(key)
            if (mapRef.compareAndSet(current, next)) return prev
        }
    }

    override fun putAll(from: Map<out K, V>) {
        if (from.isEmpty()) return
        while (true) {
            val current = mapRef.load()
            val next = LinkedHashMap(current)
            next.putAll(from)
            if (mapRef.compareAndSet(current, next)) return
        }
    }

    override fun clear() {
        mapRef.store(emptyMap())
    }

    override val keys: MutableSet<K>
        get() = KeysView()

    override val values: MutableCollection<V>
        get() = ValuesView()

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = EntriesView()

    private inner class EntriesView : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
        override val size: Int get() = mapRef.load().size

        override fun add(element: MutableMap.MutableEntry<K, V>): Boolean {
            put(element.key, element.value)
            return true
        }

        override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
            val snapshotIter = mapRef.load().entries.toList().iterator()
            return object : MutableIterator<MutableMap.MutableEntry<K, V>> {
                private var lastKey: K? = null
                private var hasLast = false

                override fun hasNext(): Boolean = snapshotIter.hasNext()

                override fun next(): MutableMap.MutableEntry<K, V> {
                    val e = snapshotIter.next()
                    lastKey = e.key
                    hasLast = true
                    return object : MutableMap.MutableEntry<K, V> {
                        override val key: K get() = e.key
                        override val value: V get() = e.value
                        override fun setValue(newValue: V): V =
                            put(e.key, newValue) ?: e.value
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
        override val size: Int get() = mapRef.load().size
        override fun contains(element: K): Boolean = containsKey(element)
        override fun remove(element: K): Boolean = this@ConcurrentMutableMap.remove(element) != null
        override fun clear() = this@ConcurrentMutableMap.clear()
        override fun add(element: K): Boolean = throw UnsupportedOperationException("Cannot add to keys set")
        override fun iterator(): MutableIterator<K> {
            val snapshotIter = mapRef.load().keys.toList().iterator()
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
        override val size: Int get() = mapRef.load().size
        override fun contains(element: V): Boolean = containsValue(element)
        override fun clear() = this@ConcurrentMutableMap.clear()
        override fun add(element: V): Boolean = throw UnsupportedOperationException("Cannot add to values collection")
        override fun iterator(): MutableIterator<V> {
            val snapshotIter = mapRef.load().values.toList().iterator()
            return object : MutableIterator<V> {
                override fun hasNext(): Boolean = snapshotIter.hasNext()
                override fun next(): V = snapshotIter.next()
                override fun remove() = throw UnsupportedOperationException("Remove via values view not supported")
            }
        }
    }
}
