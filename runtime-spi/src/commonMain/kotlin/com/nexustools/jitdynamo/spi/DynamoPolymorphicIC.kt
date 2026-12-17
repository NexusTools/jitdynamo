@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.spi

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * 4-way polymorphic inline cache accelerating property and method slot lookups on [DynamoShapeObject] instances.
 *
 * Uses immutable snapshot publishing via [AtomicReference] CAS so hit scans are lock-free and
 * zero-allocation, while concurrent misses never exceed [MAX_ENTRIES] or throw out-of-bounds errors.
 */
class DynamoPolymorphicIC(
    val name: String
) {
    enum class State {
        UNINITIALIZED,
        MONOMORPHIC,
        POLYMORPHIC,
        MEGAMORPHIC
    }

    private class IcSnapshot(
        val state: State,
        val entryCount: Int,
        val shapeIds: IntArray,
        val slotIndices: IntArray
    )

    private val snapshotRef = AtomicReference(EMPTY_SNAPSHOT)
    private val hitCountRef = AtomicLong(0L)
    private val missCountRef = AtomicLong(0L)

    val state: State
        get() = snapshotRef.load().state

    val entryCount: Int
        get() = snapshotRef.load().entryCount

    var hitCount: Long
        get() = hitCountRef.load()
        set(value) {
            hitCountRef.store(value)
        }

    var missCount: Long
        get() = missCountRef.load()
        set(value) {
            missCountRef.store(value)
        }

    fun recordHit() {
        hitCountRef.fetchAndAdd(1L)
    }

    fun recordMiss() {
        missCountRef.fetchAndAdd(1L)
    }

    fun lookupSlot(shapeId: Int): Int {
        val snap = snapshotRef.load()
        if (snap.state == State.MEGAMORPHIC) return -1
        for (i in 0 until snap.entryCount) {
            if (snap.shapeIds[i] == shapeId) {
                return snap.slotIndices[i]
            }
        }
        return -1
    }

    fun recordShape(shapeId: Int, slotIndex: Int) {
        if (slotIndex < 0) return
        while (true) {
            val current = snapshotRef.load()
            if (current.state == State.MEGAMORPHIC) return
            for (i in 0 until current.entryCount) {
                if (current.shapeIds[i] == shapeId) {
                    if (current.slotIndices[i] == slotIndex) return
                    val nextSlots = current.slotIndices.copyOf()
                    nextSlots[i] = slotIndex
                    val next = IcSnapshot(
                        state = current.state,
                        entryCount = current.entryCount,
                        shapeIds = current.shapeIds,
                        slotIndices = nextSlots
                    )
                    if (snapshotRef.compareAndSet(current, next)) return
                    continue
                }
            }
            if (current.entryCount < MAX_ENTRIES) {
                val nextShapes = current.shapeIds.copyOf()
                val nextSlots = current.slotIndices.copyOf()
                nextShapes[current.entryCount] = shapeId
                nextSlots[current.entryCount] = slotIndex
                val nextCount = current.entryCount + 1
                val nextState = if (nextCount == 1) State.MONOMORPHIC else State.POLYMORPHIC
                val next = IcSnapshot(
                    state = nextState,
                    entryCount = nextCount,
                    shapeIds = nextShapes,
                    slotIndices = nextSlots
                )
                if (snapshotRef.compareAndSet(current, next)) return
            } else {
                if (snapshotRef.compareAndSet(current, MEGAMORPHIC_SNAPSHOT)) return
            }
        }
    }

    private fun markMegamorphic() {
        while (true) {
            val current = snapshotRef.load()
            if (current.state == State.MEGAMORPHIC) return
            if (snapshotRef.compareAndSet(current, MEGAMORPHIC_SNAPSHOT)) return
        }
    }

    fun getProperty(target: Any?, hooks: DynamoRuntimeHooks): Any? {
        if (target is DynamoShapeObject) {
            val snap = snapshotRef.load()
            if (snap.state != State.MEGAMORPHIC) {
                val shapeId = target.dynamoShapeId
                for (i in 0 until snap.entryCount) {
                    if (snap.shapeIds[i] == shapeId) {
                        hitCountRef.fetchAndAdd(1L)
                        return target.readDynamoSlot(snap.slotIndices[i])
                    }
                }
                missCountRef.fetchAndAdd(1L)
                if (snap.entryCount >= MAX_ENTRIES) {
                    markMegamorphic()
                    return hooks.getProperty(target, name)
                }
                val resolved = target.resolveDynamoSlot(name)
                if (resolved >= 0) {
                    recordShape(shapeId, resolved)
                    return target.readDynamoSlot(resolved)
                }
                return hooks.getProperty(target, name)
            }
        }
        missCountRef.fetchAndAdd(1L)
        return hooks.getProperty(target, name)
    }

    fun setProperty(target: Any?, value: Any?, hooks: DynamoRuntimeHooks) {
        if (target is DynamoShapeObject) {
            val snap = snapshotRef.load()
            if (snap.state != State.MEGAMORPHIC) {
                val shapeId = target.dynamoShapeId
                for (i in 0 until snap.entryCount) {
                    if (snap.shapeIds[i] == shapeId) {
                        hitCountRef.fetchAndAdd(1L)
                        target.writeDynamoSlot(snap.slotIndices[i], value)
                        return
                    }
                }
                missCountRef.fetchAndAdd(1L)
                if (snap.entryCount >= MAX_ENTRIES) {
                    markMegamorphic()
                    hooks.setProperty(target, name, value)
                    return
                }
                val resolved = target.resolveDynamoSlot(name)
                if (resolved >= 0) {
                    recordShape(shapeId, resolved)
                    target.writeDynamoSlot(resolved, value)
                    return
                }
                hooks.setProperty(target, name, value)
                return
            }
        }
        missCountRef.fetchAndAdd(1L)
        hooks.setProperty(target, name, value)
    }

    fun snapshotEntries(): List<Pair<Int, Int>> {
        val snap = snapshotRef.load()
        return buildList(snap.entryCount) {
            for (i in 0 until snap.entryCount) {
                add(snap.shapeIds[i] to snap.slotIndices[i])
            }
        }
    }

    fun reset() {
        snapshotRef.store(EMPTY_SNAPSHOT)
        hitCountRef.store(0L)
        missCountRef.store(0L)
    }

    companion object {
        const val MAX_ENTRIES = 4

        private val EMPTY_SHAPES = IntArray(MAX_ENTRIES) { -1 }
        private val EMPTY_SLOTS = IntArray(MAX_ENTRIES) { -1 }
        private val EMPTY_SNAPSHOT = IcSnapshot(State.UNINITIALIZED, 0, EMPTY_SHAPES, EMPTY_SLOTS)
        private val MEGAMORPHIC_SNAPSHOT = IcSnapshot(State.MEGAMORPHIC, MAX_ENTRIES, EMPTY_SHAPES, EMPTY_SLOTS)
    }
}
