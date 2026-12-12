package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class CountingShapeObject(
    override val dynamoShapeId: Int,
    private val slotMap: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    var resolveCount: Int = 0
    var readCount: Int = 0
    var writeCount: Int = 0

    override fun readDynamoSlot(slot: Int): Any? {
        readCount++
        return slots[slot]
    }

    override fun writeDynamoSlot(slot: Int, value: Any?) {
        writeCount++
        slots[slot] = value
    }

    override fun resolveDynamoSlot(name: String): Int {
        resolveCount++
        return slotMap[name] ?: -1
    }
}

private class RecordingHooks : DynamoRuntimeHooks {
    var getPropertyCalls = 0
    var setPropertyCalls = 0

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = false
    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = null
    override fun dynamicConcat(left: Any?, right: Any?): Any? = "$left$right"
    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)
    override fun typeOf(value: Any?): String = "object"
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
    override fun cast(value: Any?, targetType: DynamoType): Any? = DynamoValueCodec.coerceToType(value, targetType)
    override fun getProperty(target: Any?, name: String): Any? {
        getPropertyCalls++
        return if (target is DynamoShapeObject) {
            val slot = target.resolveDynamoSlot(name)
            if (slot >= 0) target.readDynamoSlot(slot) else null
        } else null
    }
    override fun setProperty(target: Any?, name: String, value: Any?) {
        setPropertyCalls++
        if (target is DynamoShapeObject) {
            val slot = target.resolveDynamoSlot(name)
            if (slot >= 0) target.writeDynamoSlot(slot, value)
        }
    }
    override fun deleteProperty(target: Any?, name: String): Boolean = false
    override fun getIndex(target: Any?, index: Any?): Any? = null
    override fun setIndex(target: Any?, index: Any?, value: Any?) {}
    override fun deleteIndex(target: Any?, index: Any?): Boolean = false
    override fun getStatic(ownerAndMember: String): Any? = null
    override fun setStatic(ownerAndMember: String, value: Any?) {}
    override fun callDirect(functionName: String, args: Array<Any?>): Any? = null
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? = null
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = null
    override fun construct(callee: Any?, args: Array<Any?>): Any? = null
    override fun newObject(className: String?): Any = Any()
    override fun newArray(elements: Array<Any?>): Any = elements
    override fun newInstance(className: String, args: Array<Any?>): Any = Any()
    override fun createClosure(function: DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any = executor
    override fun allocCell(initialValue: Any?): Any = arrayOf(initialValue)
    override fun loadCell(cell: Any?): Any? = (cell as Array<*>)[0]
    override fun storeCell(cell: Any?, value: Any?) {
        @Suppress("UNCHECKED_CAST")
        (cell as Array<Any?>)[0] = value
    }
    override fun loadEnv(name: String): Any? = null
    override fun storeEnv(name: String, value: Any?) {}
    override fun defineEnv(name: String, value: Any?) {}
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: DynamoException(value)
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = value
}

@JestSuite
val dynamoPolymorphicICTestSuite = jestSuite("DynamoPolymorphicICTest") {
    fun shapeId(id: Int): Int = id

    it("transitionsThroughAllFourStatesAndReadsSlotsDirectlyOnHit") {
        val hooks = RecordingHooks()
        val ic = DynamoPolymorphicIC("x")

        expect(ic.state).toBe(DynamoPolymorphicIC.State.UNINITIALIZED)
        expect(ic.hitCount).toBe(0L)
        expect(ic.missCount).toBe(0L)

        val s1 = CountingShapeObject(shapeId(1), mapOf("x" to 0), arrayOf(100))
        // First access -> miss -> resolves slot and transitions to MONOMORPHIC
        expect(ic.getProperty(s1, hooks)).toBe(100)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MONOMORPHIC)
        expect(s1.resolveCount).toBe(1)
        expect(s1.readCount).toBe(1)
        expect(ic.missCount).toBe(1L)
        expect(ic.hitCount).toBe(0L)
        expect(hooks.getPropertyCalls).toBe(0)

        // Second access on same shape -> HIT without calling resolveDynamoSlot or hooks!
        expect(ic.getProperty(s1, hooks)).toBe(100)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MONOMORPHIC)
        expect(s1.resolveCount).toBe(1) // still 1!
        expect(s1.readCount).toBe(2)
        expect(ic.hitCount).toBe(1L)
        expect(hooks.getPropertyCalls).toBe(0)

        // Direct write hit without resolveDynamoSlot or hooks
        ic.setProperty(s1, 222, hooks)
        expect(s1.resolveCount).toBe(1)
        expect(s1.writeCount).toBe(1)
        expect(ic.hitCount).toBe(2L)
        expect(hooks.setPropertyCalls).toBe(0)
        expect(ic.getProperty(s1, hooks)).toBe(222)
        expect(ic.hitCount).toBe(3L)

        // Shapes 2, 3, 4 -> POLYMORPHIC (4-way)
        val s2 = CountingShapeObject(shapeId(2), mapOf("x" to 1), arrayOf("pad", 200))
        val s3 = CountingShapeObject(shapeId(3), mapOf("x" to 2), arrayOf("a", "b", 300))
        val s4 = CountingShapeObject(shapeId(4), mapOf("x" to 0), arrayOf(400))

        expect(ic.getProperty(s2, hooks)).toBe(200)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.POLYMORPHIC)
        expect(ic.getProperty(s3, hooks)).toBe(300)
        expect(ic.getProperty(s4, hooks)).toBe(400)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.POLYMORPHIC)
        expect(ic.entryCount).toBe(4)

        // All 4 shapes hit directly with zero resolve calls!
        expect(ic.getProperty(s2, hooks)).toBe(200)
        expect(ic.getProperty(s3, hooks)).toBe(300)
        expect(ic.getProperty(s4, hooks)).toBe(400)
        expect(s2.resolveCount).toBe(1)
        expect(s3.resolveCount).toBe(1)
        expect(s4.resolveCount).toBe(1)
        expect(ic.hitCount).toBe(6L)
        expect(ic.missCount).toBe(4L)
        expect(hooks.getPropertyCalls).toBe(0)

        // 5th distinct shape -> MEGAMORPHIC fallback to hooks
        val s5 = CountingShapeObject(shapeId(5), mapOf("x" to 0), arrayOf(500))
        expect(ic.getProperty(s5, hooks)).toBe(500)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(ic.missCount).toBe(5L)
        expect(hooks.getPropertyCalls).toBe(1)

        // Subsequent reads on previously cached s1 now go through hooks in MEGAMORPHIC state
        expect(ic.getProperty(s1, hooks)).toBe(222)
        expect(hooks.getPropertyCalls).toBe(2)

        ic.reset()
        expect(ic.state).toBe(DynamoPolymorphicIC.State.UNINITIALIZED)
        expect(ic.entryCount).toBe(0)
        expect(ic.hitCount).toBe(0L)
        expect(ic.missCount).toBe(0L)
    }
}
