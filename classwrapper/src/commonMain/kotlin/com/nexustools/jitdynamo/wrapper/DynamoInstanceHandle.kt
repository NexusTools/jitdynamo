package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Shared transition-tree hidden class (shape) descriptor ensuring collision-free shape IDs
 * per class name and property insertion order.
 */
@OptIn(ExperimentalAtomicApi::class)
private class DynamoInstanceShape private constructor(
    val shapeId: Int,
    val className: String,
    val slotCount: Int
) {
    private val transitions = AtomicReference<Map<String, DynamoInstanceShape>>(emptyMap())

    fun transition(propName: String): DynamoInstanceShape {
        while (true) {
            val current = transitions.load()
            current[propName]?.let { return it }
            val nextShape = DynamoInstanceShape(
                shapeId = allocateShapeId(),
                className = className,
                slotCount = slotCount + 1
            )
            val updated = HashMap<String, DynamoInstanceShape>(current.size + 1)
            updated.putAll(current)
            updated[propName] = nextShape
            if (transitions.compareAndSet(current, updated)) {
                return nextShape
            }
        }
    }

    companion object {
        private val nextShapeId = AtomicInt(1)
        private val rootShapes = AtomicReference<Map<String, DynamoInstanceShape>>(emptyMap())

        private fun allocateShapeId(): Int {
            while (true) {
                val id = nextShapeId.fetchAndAdd(1)
                if (id > 0) return id
            }
        }

        fun rootFor(className: String): DynamoInstanceShape {
            while (true) {
                val current = rootShapes.load()
                current[className]?.let { return it }
                val created = DynamoInstanceShape(
                    shapeId = allocateShapeId(),
                    className = className,
                    slotCount = 0
                )
                val updated = HashMap<String, DynamoInstanceShape>(current.size + 1)
                updated.putAll(current)
                updated[className] = created
                if (rootShapes.compareAndSet(current, updated)) {
                    return created
                }
            }
        }
    }
}

/**
 * Dynamic/compiled object instance handle backing a 1:1 class wrapper and implementing
 * [DynamoShapeObject] for O(1) polymorphic inline-cache property and method dispatch.
 */
class DynamoInstanceHandle(
    val className: String,
    private val hooks: DynamoRuntimeHooks,
    private val controller: DynamoClassController? = null,
    internal val backingObject: Any? = null
) : DynamoShapeObject {
    private var currentShape: DynamoInstanceShape = DynamoInstanceShape.rootFor(className)
    private val slotByName = LinkedHashMap<String, Int>()
    private val slotValues = ArrayList<Any?>()

    override val dynamoShapeId: Int
        get() = currentShape.shapeId

    internal var compiledInstance: Any? = null
    internal var compiledModuleRef: DynamoCompiledModule? = null
    internal var ctorArgsSnapshot: Array<Any?>? = null

    internal fun snapshotSlots(): Map<String, Int> = slotByName.toMap()

    fun readProperty(name: String): Any? {
        val compiled = compiledInstance
        if (compiled != null) {
            val (found, value) = DynamoBackendBridge.readCompiledProperty(compiled, name)
            if (found) return value
        }
        val backing = backingObject
        if (backing != null && backing !== this) {
            val (found, value) = DynamoBackendBridge.readCompiledProperty(backing, name)
            if (found) return value
            val viaHooks = hooks.getProperty(backing, name)
            if (viaHooks != null) return viaHooks
        }
        val slot = slotByName[name]
        if (slot != null) {
            return slotValues[slot]
        }
        return hooks.getProperty(backing ?: this, name)
    }

    fun writeProperty(name: String, value: Any?) {
        val compiled = compiledInstance
        if (compiled != null) {
            DynamoBackendBridge.writeCompiledProperty(compiled, name, value)
        }
        val backing = backingObject
        if (backing != null && backing !== this) {
            DynamoBackendBridge.writeCompiledProperty(backing, name, value)
            hooks.setProperty(backing, name, value)
        }
        val slot = resolveDynamoSlot(name)
        slotValues[slot] = value
    }

    fun invokeMethod(name: String, vararg args: Any?): Any? =
        invokeMethodWithArray(name, arrayOf(*args))

    fun invokeMethodWithArray(name: String, args: Array<Any?> = emptyArray()): Any? {
        if (controller != null) {
            return controller.invokeMethod(this, name, args)
        }
        val target = compiledInstance ?: backingObject ?: this
        return hooks.callMethod(target, name, args)
    }

    fun unwrap(): Any? = compiledInstance ?: backingObject ?: this

    override fun readDynamoSlot(slot: Int): Any? =
        if (slot in slotValues.indices) slotValues[slot] else null

    override fun writeDynamoSlot(slot: Int, value: Any?) {
        if (slot in slotValues.indices) {
            slotValues[slot] = value
        }
    }

    override fun resolveDynamoSlot(name: String): Int {
        val existing = slotByName[name]
        if (existing != null) return existing
        val idx = slotValues.size
        slotValues.add(null)
        slotByName[name] = idx
        currentShape = currentShape.transition(name)
        return idx
    }
}
