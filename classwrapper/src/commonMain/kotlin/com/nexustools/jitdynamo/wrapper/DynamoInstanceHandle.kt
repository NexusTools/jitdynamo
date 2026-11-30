package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject

/**
 * Dynamic/compiled object instance handle backing a 1:1 class wrapper and implementing
 * [DynamoShapeObject] for O(1) polymorphic inline-cache property and method dispatch.
 */
class DynamoInstanceHandle(
    val className: String,
    private val hooks: DynamoRuntimeHooks,
    private val controller: DynamoClassController? = null,
    internal val backingObject: Any? = null,
    override val dynamoShapeId: Int = computeShapeId(className)
) : DynamoShapeObject {
    private val slotByName = LinkedHashMap<String, Int>()
    private val slotValues = ArrayList<Any?>()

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
        return hooks.getProperty(backing ?: slotValues, name)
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
        val slot = slotByName.getOrPut(name) {
            val idx = slotValues.size
            slotValues.add(null)
            idx
        }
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
        return idx
    }

    private companion object {
        fun computeShapeId(name: String): Int {
            val h = name.hashCode()
            return if (h == 0) 1 else h and 0x7FFFFFFF
        }
    }
}
