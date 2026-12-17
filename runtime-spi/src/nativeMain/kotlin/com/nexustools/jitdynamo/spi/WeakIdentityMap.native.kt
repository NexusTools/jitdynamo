@file:OptIn(ExperimentalAtomicApi::class, ExperimentalNativeApi::class)

package com.nexustools.jitdynamo.spi

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.identityHashCode
import kotlin.native.ref.WeakReference

internal actual class WeakIdentityMap<K : Any, V : Any> actual constructor() {
    private class BucketNode<K : Any, V : Any>(
        val hash: Int,
        val ref: WeakReference<K>,
        val value: V,
        val next: BucketNode<K, V>?
    )

    private class Table<K : Any, V : Any>(
        val mask: Int,
        val buckets: Array<BucketNode<K, V>?>,
        val count: Int
    )

    private val tableRef = AtomicReference(
        Table<K, V>(
            mask = INITIAL_CAPACITY - 1,
            buckets = arrayOfNulls(INITIAL_CAPACITY),
            count = 0
        )
    )

    private fun spread(raw: Int): Int = raw xor (raw ushr 16)

    actual operator fun get(key: K): V? {
        val h = spread(key.identityHashCode())
        val t = tableRef.load()
        var node = t.buckets[h and t.mask]
        while (node != null) {
            if (node.hash == h && node.ref.get() === key) {
                return node.value
            }
            node = node.next
        }
        return null
    }

    actual fun getOrPut(key: K, defaultValue: () -> V): V {
        get(key)?.let { return it }
        val h = spread(key.identityHashCode())
        var created: V? = null
        while (true) {
            val current = tableRef.load()
            val bucketIndex = h and current.mask
            var existing = current.buckets[bucketIndex]
            while (existing != null) {
                if (existing.hash == h && existing.ref.get() === key) {
                    return existing.value
                }
                existing = existing.next
            }
            val valueToInsert = created ?: defaultValue().also { created = it }
            val nextTable = insertEntry(current, bucketIndex, h, WeakReference(key), valueToInsert)
            if (tableRef.compareAndSet(current, nextTable)) {
                return valueToInsert
            }
        }
    }

    private fun insertEntry(
        current: Table<K, V>,
        bucketIndex: Int,
        hash: Int,
        ref: WeakReference<K>,
        value: V
    ): Table<K, V> {
        var rebuiltHead: BucketNode<K, V>? = null
        var liveInBucket = 0
        var droppedInBucket = 0
        var cursor = current.buckets[bucketIndex]
        while (cursor != null) {
            if (cursor.ref.get() != null) {
                rebuiltHead = BucketNode(cursor.hash, cursor.ref, cursor.value, rebuiltHead)
                liveInBucket++
            } else {
                droppedInBucket++
            }
            cursor = cursor.next
        }
        val newHead = BucketNode(hash, ref, value, rebuiltHead)
        val estimatedCount = (current.count - droppedInBucket).coerceAtLeast(0) + 1
        val capacity = current.mask + 1
        if (estimatedCount > capacity * 2) {
            return rehash(current, newHead, bucketIndex, capacity * 2)
        }
        val newBuckets = current.buckets.copyOf()
        newBuckets[bucketIndex] = newHead
        return Table(current.mask, newBuckets, estimatedCount)
    }

    private fun rehash(
        current: Table<K, V>,
        newBucketHead: BucketNode<K, V>,
        replacedBucket: Int,
        newCapacity: Int
    ): Table<K, V> {
        val newMask = newCapacity - 1
        val newBuckets = arrayOfNulls<BucketNode<K, V>?>(newCapacity)
        var liveCount = 0
        for (i in current.buckets.indices) {
            var cursor = if (i == replacedBucket) newBucketHead else current.buckets[i]
            while (cursor != null) {
                if (cursor.ref.get() != null) {
                    val idx = cursor.hash and newMask
                    newBuckets[idx] = BucketNode(cursor.hash, cursor.ref, cursor.value, newBuckets[idx])
                    liveCount++
                }
                cursor = cursor.next
            }
        }
        return Table(newMask, newBuckets, liveCount)
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
    }
}
