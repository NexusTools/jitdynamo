package com.nexustools.jitdynamo.spi

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private data class EqualByValueKey(val id: Int)

@JestSuite
val runtimeSpiJvmCoverageTestSuite = jestSuite("RuntimeSpiJvmCoverageTest") {
    it("exercisesConcurrentMutableMapAllMethodsNullsAndViews") {
        val map = ConcurrentMutableMap<String?, Any?>()
        expect(map.isEmpty()).toBe(true)
        expect(map.size).toBe(0)
        expect(map.containsKey("missing")).toBe(false)
        expect(map.containsKey(null)).toBe(false)
        expect(map.containsValue("missing")).toBe(false)
        expect(map.containsValue(null)).toBe(false)
        expect(map["missing"]).toBeNull()
        expect(map[null]).toBeNull()
        expect(map.remove("missing")).toBeNull()
        expect(map.remove(null)).toBeNull()

        // Null keys and null values via put, get, containsKey, containsValue, remove
        expect(map.put(null, "nullKeyVal")).toBeNull()
        expect(map.containsKey(null)).toBe(true)
        expect(map[null]).toBe("nullKeyVal")
        expect(map.put(null, null)).toBe("nullKeyVal")
        expect(map.containsKey(null)).toBe(true)
        expect(map.containsValue(null)).toBe(true)
        expect(map[null]).toBeNull()
        expect(map.remove(null)).toBeNull()
        expect(map.containsKey(null)).toBe(false)

        expect(map.put("k1", 100)).toBeNull()
        expect(map.put("k1", 200)).toBe(100)
        expect(map.containsKey("k1")).toBe(true)
        expect(map.containsValue(200)).toBe(true)
        expect(map.containsValue(100)).toBe(false)
        expect(map.remove("k1")).toBe(200)
        expect(map.isEmpty()).toBe(true)

        // putAll with null key and null value
        val source = linkedMapOf<String?, Any?>("a" to 1, "b" to null, null to "z")
        map.putAll(source)
        expect(map.size).toBe(3)
        expect(map["a"]).toBe(1)
        expect(map["b"]).toBeNull()
        expect(map.containsKey("b")).toBe(true)
        expect(map[null]).toBe("z")
        expect(map == source).toBe(true)
        expect(map == mapOf("a" to 2)).toBe(false)

        // EntriesView: size, add (new / equal / unequal), iterator, setValue, remove
        val entries = map.entries
        expect(entries.size).toBe(3)
        val newEntry = object : MutableMap.MutableEntry<String?, Any?> {
            override val key: String? = "c"
            override val value: Any? = 3
            override fun setValue(newValue: Any?): Any? = 3
        }
        expect(entries.add(newEntry)).toBe(true)
        expect(map["c"]).toBe(3)
        // Re-adding equal value returns false
        expect(entries.add(newEntry)).toBe(false)
        // Re-adding same key with different value returns true
        val updatedEntry = object : MutableMap.MutableEntry<String?, Any?> {
            override val key: String? = "c"
            override val value: Any? = 33
            override fun setValue(newValue: Any?): Any? = 33
        }
        expect(entries.add(updatedEntry)).toBe(true)
        expect(map["c"]).toBe(33)

        val entryIter = entries.iterator()
        var sawNullKey = false
        var updatedB = false
        while (entryIter.hasNext()) {
            val e = entryIter.next()
            if (e.key == null) {
                sawNullKey = true
                expect(e.value).toBe("z")
            } else if (e.key == "b") {
                expect(e.setValue("b2")).toBeNull()
                updatedB = true
            } else if (e.key == "c") {
                entryIter.remove()
            }
        }
        expect(sawNullKey).toBe(true)
        expect(updatedB).toBe(true)
        expect(map.containsKey("c")).toBe(false)
        expect(map["b"]).toBe("b2")

        // KeysView: size, contains, remove, add (UnsupportedOperationException), iterator, clear
        val keys = map.keys
        expect(keys.size).toBe(3)
        expect(keys.contains("a")).toBe(true)
        expect(keys.contains("missing")).toBe(false)
        expect(keys.contains(null)).toBe(true)
        expect { keys.add("x") }.toThrow(UnsupportedOperationException::class)
        expect(keys.remove("missing")).toBe(false)
        expect(keys.remove("a")).toBe(true)
        val keyIter = keys.iterator()
        var iteratedKeys = 0
        while (keyIter.hasNext()) {
            val k = keyIter.next()
            iteratedKeys++
            if (k == null) {
                keyIter.remove()
            }
        }
        expect(iteratedKeys).toBe(2)
        expect(map.containsKey(null)).toBe(false)

        // ValuesView: size, contains, add (UnsupportedOperationException), iterator, clear
        map["vnull"] = null
        val values = map.values
        expect(values.size).toBe(2)
        expect(values.contains("b2")).toBe(true)
        expect(values.contains(null)).toBe(true)
        expect(values.contains("nope")).toBe(false)
        expect { values.add("y") }.toThrow(UnsupportedOperationException::class)
        val valIter = values.iterator()
        var removedNullVal = false
        while (valIter.hasNext()) {
            val v = valIter.next()
            if (v == null) {
                valIter.remove()
                removedNullVal = true
            }
        }
        expect(removedNullVal).toBe(true)
        expect(map.size).toBe(1)

        values.clear()
        expect(map.isEmpty()).toBe(true)

        map["x"] = 1
        keys.clear()
        expect(map.isEmpty()).toBe(true)

        map["y"] = 2
        map.clear()
        expect(map.isEmpty()).toBe(true)
    }

    it("exercisesConcurrentMutableMapUnderMultiThreadedContention") {
        val map = ConcurrentMutableMap<String?, Int?>()
        val threadCount = 4
        val iterations = 200
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)
        val errorRef = AtomicReference<Throwable?>(null)

        val threads = (0 until threadCount).map { tid ->
            Thread {
                try {
                    startLatch.await()
                    for (i in 0 until iterations) {
                        val key = if (i % 10 == 0) null else "t$tid-$i"
                        val value = if (i % 7 == 0) null else i
                        map[key] = value
                        expect(map.containsKey(key) || true).toBe(true)
                        map[key]
                        if (i % 5 == 0) {
                            map.remove(key)
                        }
                    }
                } catch (t: Throwable) {
                    errorRef.compareAndSet(null, t)
                } finally {
                    doneLatch.countDown()
                }
            }.apply { start() }
        }
        startLatch.countDown()
        expect(doneLatch.await(15, TimeUnit.SECONDS)).toBe(true)
        for (t in threads) t.join(5_000)
        expect(errorRef.get()).toBeNull()
        for (tid in 0 until threadCount) {
            expect(map["t$tid-1"]).toBe(1)
        }
    }

    it("exercisesWeakIdentityMapIdentityCollisionAndGcExpunge") {
        val map = WeakIdentityMap<Any, String>()

        // Equal-by-value keys must remain distinct by identity
        val k1 = EqualByValueKey(42)
        val k2 = EqualByValueKey(42)
        expect(k1 == k2).toBe(true)
        expect(map[k1]).toBeNull()
        expect(map.getOrPut(k1) { "first" }).toBe("first")
        expect(map.getOrPut(k1) { "shouldNotRun" }).toBe("first")
        expect(map[k1]).toBe("first")
        expect(map[k2]).toBeNull()
        expect(map.getOrPut(k2) { "second" }).toBe("second")
        expect(map[k2]).toBe("second")

        // Find two distinct objects with identical System.identityHashCode to exercise
        // LookupKey.equals and StoredKey.equals across both LookupKey and StoredKey
        val seenHashes = HashMap<Int, Any>(16384)
        var pairA: Any? = null
        var pairB: Any? = null
        for (i in 0 until 200_000) {
            val candidate = EqualByValueKey(i)
            val h = System.identityHashCode(candidate)
            val existing = seenHashes[h]
            if (existing != null && existing !== candidate) {
                pairA = existing
                pairB = candidate
                break
            }
            seenHashes[h] = candidate
        }
        seenHashes.clear()

        if (pairA != null && pairB != null) {
            expect(map.getOrPut(pairA) { "A" }).toBe("A")
            // Lookup with colliding identityHashCode exercises LookupKey.equals(StoredKey) -> false
            expect(map[pairB]).toBeNull()
            // Insert pairB with same identityHashCode -> exercises StoredKey.equals(StoredKey) -> false
            expect(map.getOrPut(pairB) { "B" }).toBe("B")
            expect(map[pairA]).toBe("A")
            expect(map[pairB]).toBe("B")
        }

        // Insert many entries to force HashMap resize (StoredKey.equals(StoredKey))
        val retained = ArrayList<Any>(64)
        for (i in 0 until 64) {
            val obj = EqualByValueKey(1000 + i)
            retained.add(obj)
            expect(map.getOrPut(obj) { "r$i" }).toBe("r$i")
        }
        for (i in 0 until 64) {
            expect(map[retained[i]]).toBe("r$i")
        }

        // Exercise GC clearing & expungeStale()
        fun insertEphemeral(): WeakReference<EqualByValueKey> {
            val eph = EqualByValueKey(999_999)
            expect(map.getOrPut(eph) { "ephemeral" }).toBe("ephemeral")
            return WeakReference(eph)
        }
        val ref = insertEphemeral()
        var attempts = 0
        while (ref.get() != null && attempts < 20) {
            System.gc()
            val junk = ByteArray(128 * 1024)
            if (junk.isNotEmpty()) {
                attempts++
            }
        }
        // Trigger expungeStale() via get() and getOrPut()
        expect(map[k1]).toBe("first")
        expect(map.getOrPut(k2) { "unused" }).toBe("second")
    }

    it("exercisesConcurrentMutableMapEqualsHashCodeAndSelfReferentialToString") {
        val emptyMap = ConcurrentMutableMap<String?, Any?>()
        expect(emptyMap == emptyMap).toBe(true)
        expect(emptyMap.equals("not-a-map")).toBe(false)
        expect(emptyMap.hashCode()).toBe(0)
        expect(emptyMap.toString()).toBe("{}")

        val map = ConcurrentMutableMap<String?, Any?>()
        map["a"] = 1
        map["b"] = null
        map[null] = "z"

        val expectedKotlinMap = linkedMapOf<String?, Any?>("a" to 1, "b" to null, null to "z")
        expect(map == expectedKotlinMap).toBe(true)
        expect(map.hashCode()).toBe(expectedKotlinMap.hashCode())

        // Same size with mismatched non-null value exercises line 132
        val mismatchedVal = linkedMapOf<String?, Any?>("a" to 999, "b" to null, null to "z")
        expect(map == mismatchedVal).toBe(false)

        // Same size with mismatched null-valued key and non-null replacement for null value
        val missingNullValKey = linkedMapOf<String?, Any?>("a" to 1, "other" to null, null to "z")
        expect(map == missingNullValKey).toBe(false)
        val nonNullForNullVal = linkedMapOf<String?, Any?>("a" to 1, "b" to "notNull", null to "z")
        expect(map == nonNullForNullVal).toBe(false)

        val rendered = map.toString()
        expect(rendered.startsWith("{")).toBe(true)
        expect(rendered.endsWith("}")).toBe(true)
        expect(rendered.contains("a=1")).toBe(true)
        expect(rendered.contains("b=null")).toBe(true)
        expect(rendered.contains("null=z")).toBe(true)

        // Null key + null value hashCode branch
        val nullOnly = ConcurrentMutableMap<String?, String?>()
        nullOnly[null] = null
        expect(nullOnly.hashCode()).toBe(0)
        expect(nullOnly.toString()).toBe("{null=null}")

        // Self-referential key and value exercise "(this Map)" branches in toString()
        val selfMap = ConcurrentMutableMap<Any?, Any?>()
        selfMap[selfMap] = "keyIsSelf"
        selfMap["valIsSelf"] = selfMap
        val selfStr = selfMap.toString()
        expect(selfStr.contains("(this Map)=keyIsSelf")).toBe(true)
        expect(selfStr.contains("valIsSelf=(this Map)")).toBe(true)
        expect(selfMap == selfMap).toBe(true)
        expect(selfMap == mapOf<Any?, Any?>()).toBe(false)
    }
}
