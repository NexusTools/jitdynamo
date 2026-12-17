package com.nexustools.jitdynamo.spi

internal actual class ConcurrentMutableMap<K, V> actual constructor() : MutableMap<K, V> {
    private val backing = LinkedHashMap<K, V>()

    override val size: Int get() = backing.size
    override fun isEmpty(): Boolean = backing.isEmpty()
    override fun containsKey(key: K): Boolean = backing.containsKey(key)
    override fun containsValue(value: V): Boolean = backing.containsValue(value)
    override fun get(key: K): V? = backing[key]
    override fun put(key: K, value: V): V? = backing.put(key, value)
    override fun remove(key: K): V? = backing.remove(key)
    override fun putAll(from: Map<out K, V>) = backing.putAll(from)
    override fun clear() = backing.clear()
    override val keys: MutableSet<K> get() = backing.keys
    override val values: MutableCollection<V> get() = backing.values
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>> get() = backing.entries
}
