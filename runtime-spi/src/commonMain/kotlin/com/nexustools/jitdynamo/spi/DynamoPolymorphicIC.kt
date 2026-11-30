package com.nexustools.jitdynamo.spi

/**
 * 4-way polymorphic inline cache accelerating property and method slot lookups on [DynamoShapeObject] instances.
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

    private val shapeIds = IntArray(MAX_ENTRIES) { -1 }
    private val slotIndices = IntArray(MAX_ENTRIES) { -1 }

    var state: State = State.UNINITIALIZED
        private set

    var entryCount: Int = 0
        private set

    var hitCount: Long = 0L
    var missCount: Long = 0L

    fun lookupSlot(shapeId: Int): Int {
        if (state == State.MEGAMORPHIC) return -1
        for (i in 0 until entryCount) {
            if (shapeIds[i] == shapeId) {
                return slotIndices[i]
            }
        }
        return -1
    }

    fun recordShape(shapeId: Int, slotIndex: Int) {
        if (slotIndex < 0 || state == State.MEGAMORPHIC) return
        for (i in 0 until entryCount) {
            if (shapeIds[i] == shapeId) {
                slotIndices[i] = slotIndex
                return
            }
        }
        if (entryCount < MAX_ENTRIES) {
            shapeIds[entryCount] = shapeId
            slotIndices[entryCount] = slotIndex
            entryCount++
            state = if (entryCount == 1) State.MONOMORPHIC else State.POLYMORPHIC
        } else {
            state = State.MEGAMORPHIC
        }
    }

    fun getProperty(target: Any?, hooks: DynamoRuntimeHooks): Any? {
        if (target is DynamoShapeObject && state != State.MEGAMORPHIC) {
            val shapeId = target.dynamoShapeId
            for (i in 0 until entryCount) {
                if (shapeIds[i] == shapeId) {
                    hitCount++
                    return target.readDynamoSlot(slotIndices[i])
                }
            }
            missCount++
            if (entryCount >= MAX_ENTRIES) {
                state = State.MEGAMORPHIC
                return hooks.getProperty(target, name)
            }
            val resolved = target.resolveDynamoSlot(name)
            if (resolved >= 0) {
                recordShape(shapeId, resolved)
                return target.readDynamoSlot(resolved)
            }
            return hooks.getProperty(target, name)
        }
        missCount++
        return hooks.getProperty(target, name)
    }

    fun setProperty(target: Any?, value: Any?, hooks: DynamoRuntimeHooks) {
        if (target is DynamoShapeObject && state != State.MEGAMORPHIC) {
            val shapeId = target.dynamoShapeId
            for (i in 0 until entryCount) {
                if (shapeIds[i] == shapeId) {
                    hitCount++
                    target.writeDynamoSlot(slotIndices[i], value)
                    return
                }
            }
            missCount++
            if (entryCount >= MAX_ENTRIES) {
                state = State.MEGAMORPHIC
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
        missCount++
        hooks.setProperty(target, name, value)
    }

    fun snapshotEntries(): List<Pair<Int, Int>> = buildList(entryCount) {
        for (i in 0 until entryCount) {
            add(shapeIds[i] to slotIndices[i])
        }
    }

    fun reset() {
        for (i in 0 until MAX_ENTRIES) {
            shapeIds[i] = -1
            slotIndices[i] = -1
        }
        entryCount = 0
        state = State.UNINITIALIZED
        hitCount = 0L
        missCount = 0L
    }

    companion object {
        const val MAX_ENTRIES = 4
    }
}
