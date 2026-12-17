package com.nexustools.jitdynamo.spi

import java.util.concurrent.ConcurrentHashMap

internal actual class ConcurrentMutableMap<K, V> actual constructor() : MutableMap<K, V> {
    private val backing = ConcurrentHashMap<Any, Any>()

    private fun encodeKey(key: K): Any = key ?: NULL_SENTINEL

    @Suppress("UNCHECKED_CAST")
    private fun decodeKey(raw: Any): K = (if (raw === NULL_SENTINEL) null else raw) as K

    private fun encodeValue(value: V): Any = value ?: NULL_SENTINEL

    @Suppress("UNCHECKED_CAST")
    private fun decodeValue(raw: Any?): V = (if (raw === NULL_SENTINEL) null else raw) as V

    override val size: Int
        get() = backing.size

    override fun isEmpty(): Boolean = backing.isEmpty()

    override fun containsKey(key: K): Boolean = backing.containsKey(encodeKey(key))

    override fun containsValue(value: V): Boolean = backing.containsValue(encodeValue(value))

    override fun get(key: K): V? {
        val raw = backing[encodeKey(key)] ?: return null
        return decodeValue(raw)
    }

    override fun put(key: K, value: V): V? {
        val prev = backing.put(encodeKey(key), encodeValue(value)) ?: return null
        return decodeValue(prev)
    }

    override fun remove(key: K): V? {
        val prev = backing.remove(encodeKey(key)) ?: return null
        return decodeValue(prev)
    }

    override fun putAll(from: Map<out K, V>) {
        for ((k, v) in from) {
            backing[encodeKey(k)] = encodeValue(v)
        }
    }

    override fun clear() {
        backing.clear()
    }

    override val keys: MutableSet<K>
        get() = KeysView()

    override val values: MutableCollection<V>
        get() = ValuesView()

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = EntriesView()

    private inner class EntriesView : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
        override val size: Int get() = backing.size

        override fun add(element: MutableMap.MutableEntry<K, V>): Boolean {
            val encodedKey = encodeKey(element.key)
            val encodedVal = encodeValue(element.value)
            val prev = backing.put(encodedKey, encodedVal)
            return prev == null || prev != encodedVal
        }

        override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
            val rawIter = backing.entries.iterator()
            return object : MutableIterator<MutableMap.MutableEntry<K, V>> {
                override fun hasNext(): Boolean = rawIter.hasNext()

                override fun next(): MutableMap.MutableEntry<K, V> {
                    val rawEntry = rawIter.next()
                    return object : MutableMap.MutableEntry<K, V> {
                        override val key: K get() = decodeKey(rawEntry.key)
                        override val value: V get() = decodeValue(rawEntry.value)
                        override fun setValue(newValue: V): V =
                            decodeValue(rawEntry.setValue(encodeValue(newValue)))
                    }
                }

                override fun remove() {
                    rawIter.remove()
                }
            }
        }
    }

    private inner class KeysView : AbstractMutableSet<K>() {
        override val size: Int get() = backing.size
        override fun contains(element: K): Boolean = containsKey(element)
        override fun remove(element: K): Boolean = backing.remove(encodeKey(element)) != null
        override fun clear() = backing.clear()
        override fun add(element: K): Boolean = throw UnsupportedOperationException("Cannot add to keys set")
        override fun iterator(): MutableIterator<K> {
            val rawIter = backing.keys.iterator()
            return object : MutableIterator<K> {
                override fun hasNext(): Boolean = rawIter.hasNext()
                override fun next(): K = decodeKey(rawIter.next())
                override fun remove() = rawIter.remove()
            }
        }
    }

    private inner class ValuesView : AbstractMutableCollection<V>() {
        override val size: Int get() = backing.size
        override fun contains(element: V): Boolean = containsValue(element)
        override fun clear() = backing.clear()
        override fun add(element: V): Boolean = throw UnsupportedOperationException("Cannot add to values collection")
        override fun iterator(): MutableIterator<V> {
            val rawIter = backing.values.iterator()
            return object : MutableIterator<V> {
                override fun hasNext(): Boolean = rawIter.hasNext()
                override fun next(): V = decodeValue(rawIter.next())
                override fun remove() = rawIter.remove()
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Map<*, *>) return false
        if (other.size != size) return false
        for ((k, v) in entries) {
            if (v == null) {
                if (!other.containsKey(k) || other[k] != null) return false
            } else if (other[k] != v) {
                return false
            }
        }
        return true
    }

    override fun hashCode(): Int {
        var h = 0
        for ((k, v) in entries) {
            h += (k?.hashCode() ?: 0) xor (v?.hashCode() ?: 0)
        }
        return h
    }

    override fun toString(): String = entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
        "${if (k === this) "(this Map)" else k}=${if (v === this) "(this Map)" else v}"
    }

    private companion object {
        val NULL_SENTINEL = Any()
    }
}
