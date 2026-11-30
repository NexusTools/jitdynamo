package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class CovForeignValue(
    override val foreignLanguageTag: String = "custom",
    private val prim: Any? = null,
    private val boolVal: Boolean? = null,
    private val longVal: Long? = null,
    private val doubleVal: Double? = null,
    private val strVal: String? = null,
    private val bytesVal: ByteArray? = null,
    private val listVal: List<Any?>? = null,
    private val mapVal: Map<String, Any?>? = null,
    private val shapeVal: DynamoShapeObject? = null,
    private val callableVal: DynamoCallable? = null
) : DynamoForeignValue {
    override fun unwrapPrimitiveOrNull(): Any? = prim
    override fun asForeignBool(): Boolean? = boolVal
    override fun asForeignLong(): Long? = longVal
    override fun asForeignDouble(): Double? = doubleVal
    override fun asForeignString(): String? = strVal
    override fun asForeignBytes(): ByteArray? = bytesVal
    override fun asForeignList(): List<Any?>? = listVal
    override fun asForeignMap(): Map<String, Any?>? = mapVal
    override fun asForeignShapeObject(): DynamoShapeObject? = shapeVal
    override fun asForeignCallable(): DynamoCallable? = callableVal
}

private class CovMapShape(
    override val dynamoShapeId: Int,
    private val backing: MutableMap<String, Any?>
) : DynamoShapeObject, MutableMap<String, Any?> by backing {
    override fun readDynamoSlot(slot: Int): Any? = null
    override fun writeDynamoSlot(slot: Int, value: Any?) {}
    override fun resolveDynamoSlot(name: String): Int = -1
    override fun equals(other: Any?): Boolean = backing == other
    override fun hashCode(): Int = backing.hashCode()
    override fun toString(): String = backing.toString()
}

private class CovCompiledFn(override val declaration: DynamoFunctionDecl) : DynamoCompiledFunction {
    override val tier = DynamoExecutionTier.INTERPRETER
    override val invocationCount = 0L
    override val backEdgeCount = 0L
    override val icSlots = emptyList<DynamoPolymorphicIC>()
    override fun invoke(args: Array<Any?>, receiver: Any?): Any? = args.size
}

private class CovCompiledMod(override val declaration: DynamoModule) : DynamoCompiledModule {
    override val tier = DynamoExecutionTier.INTERPRETER
    override val functions = emptyMap<String, DynamoCompiledFunction>()
    override fun getFunction(idOrName: String): DynamoCompiledFunction? = null
    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? = args.size
    override fun executeTopLevelInit(): Any? = Unit
}

private class CovNamedFoo

private class SpiTestShape(
    override val dynamoShapeId: Int,
    private val map: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    var resolves = 0
    override fun readDynamoSlot(slot: Int): Any? = slots[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        slots[slot] = value
    }
    override fun resolveDynamoSlot(name: String): Int {
        resolves++
        return map[name] ?: -1
    }
}

private class SpiTestHooks : DynamoRuntimeHooks {
    val fallbackProps = HashMap<String, Any?>()
    var getCalls = 0
    var setCalls = 0

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = false
    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = null
    override fun dynamicConcat(left: Any?, right: Any?): Any? = "$left$right"
    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)
    override fun typeOf(value: Any?): String = "object"
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
    override fun cast(value: Any?, targetType: DynamoType): Any? = DynamoValueCodec.coerceToType(value, targetType)
    override fun getProperty(target: Any?, name: String): Any? {
        getCalls++
        if (target is DynamoShapeObject) {
            val s = target.resolveDynamoSlot(name)
            if (s >= 0) return target.readDynamoSlot(s)
        }
        return fallbackProps[name]
    }
    override fun setProperty(target: Any?, name: String, value: Any?) {
        setCalls++
        if (target is DynamoShapeObject) {
            val s = target.resolveDynamoSlot(name)
            if (s >= 0) {
                target.writeDynamoSlot(s, value)
                return
            }
        }
        fallbackProps[name] = value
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

class DynamoSpiCoverageTest {
    @Test
    fun exercisesAllPolymorphicIcBranchesAndLookupPaths() {
        val hooks = SpiTestHooks()
        val ic = DynamoPolymorphicIC("prop")

        assertEquals(-1, ic.lookupSlot(1))
        ic.recordShape(1, -1) // negative slot ignored
        assertEquals(DynamoPolymorphicIC.State.UNINITIALIZED, ic.state)

        ic.recordShape(10, 0)
        assertEquals(DynamoPolymorphicIC.State.MONOMORPHIC, ic.state)
        assertEquals(0, ic.lookupSlot(10))
        assertEquals(-1, ic.lookupSlot(99))

        // Duplicate shape updates slot without increasing entryCount
        ic.recordShape(10, 2)
        assertEquals(1, ic.entryCount)
        assertEquals(2, ic.lookupSlot(10))
        assertEquals(listOf(10 to 2), ic.snapshotEntries())

        // Non-shape fallback for getProperty and setProperty
        ic.setProperty("not-a-shape", "fallbackVal", hooks)
        assertEquals(1, hooks.setCalls)
        assertEquals("fallbackVal", ic.getProperty("not-a-shape", hooks))
        assertEquals(1, hooks.getCalls)

        // Shape without matching slot falls back to hooks
        val missingPropShape = SpiTestShape(20, emptyMap(), emptyArray())
        ic.setProperty(missingPropShape, 77, hooks)
        assertEquals(2, hooks.setCalls)
        assertEquals(77, ic.getProperty(missingPropShape, hooks))
        assertEquals(2, hooks.getCalls)
        assertEquals(1, ic.entryCount)

        // setProperty miss -> resolve -> record -> hit
        val setTarget = SpiTestShape(30, mapOf("prop" to 0), arrayOf(0))
        ic.setProperty(setTarget, 555, hooks)
        assertEquals(DynamoPolymorphicIC.State.POLYMORPHIC, ic.state)
        assertEquals(555, setTarget.readDynamoSlot(0))
        ic.setProperty(setTarget, 666, hooks)
        assertEquals(666, setTarget.readDynamoSlot(0))
        assertEquals(1, setTarget.resolves)

        // Fill up to 4 entries then go MEGAMORPHIC
        ic.recordShape(40, 0)
        ic.recordShape(50, 0)
        assertEquals(4, ic.entryCount)
        assertEquals(DynamoPolymorphicIC.State.POLYMORPHIC, ic.state)
        ic.recordShape(60, 0)
        assertEquals(DynamoPolymorphicIC.State.MEGAMORPHIC, ic.state)
        assertEquals(-1, ic.lookupSlot(10))
        ic.recordShape(70, 0) // ignored when megamorphic
        assertEquals(4, ic.entryCount)

        // setProperty when megamorphic goes straight to hooks
        ic.setProperty(setTarget, 777, hooks)
        assertEquals(777, setTarget.readDynamoSlot(0))
        assertEquals(3, hooks.setCalls)

        // Separate IC reaching MEGAMORPHIC directly via 5th shape inside setProperty()
        val setIc = DynamoPolymorphicIC("prop")
        for (sid in 1..4) {
            setIc.setProperty(SpiTestShape(sid, mapOf("prop" to 0), arrayOf(0)), sid, hooks)
        }
        assertEquals(4, setIc.entryCount)
        assertEquals(DynamoPolymorphicIC.State.POLYMORPHIC, setIc.state)
        val fifth = SpiTestShape(5, mapOf("prop" to 0), arrayOf(0))
        setIc.setProperty(fifth, 500, hooks)
        assertEquals(DynamoPolymorphicIC.State.MEGAMORPHIC, setIc.state)
        assertEquals(500, fifth.readDynamoSlot(0))
    }

    @Test
    fun exercisesAllValueCodecConversionsAndSpiModels() {
        assertEquals(0L, DynamoValueCodec.toLong(null))
        assertEquals(5L, DynamoValueCodec.toLong(5.toByte()))
        assertEquals(6L, DynamoValueCodec.toLong(6.toShort()))
        assertEquals(7L, DynamoValueCodec.toLong(7))
        assertEquals(8L, DynamoValueCodec.toLong(8L))
        assertEquals(1L, DynamoValueCodec.toLong(true))
        assertEquals(0L, DynamoValueCodec.toLong(false))
        assertEquals(9L, DynamoValueCodec.toLong(9.7f))
        assertEquals(10L, DynamoValueCodec.toLong(10.9))
        assertEquals(65L, DynamoValueCodec.toLong('A'))
        assertEquals(12L, DynamoValueCodec.toLong("12.8"))
        assertEquals(0L, DynamoValueCodec.toLong("not-a-num"))
        assertEquals(42, DynamoValueCodec.toInt("42"))
        assertFailsWith<DynamoException> { DynamoValueCodec.toLong(Any()) }

        assertEquals(0.0, DynamoValueCodec.toDouble(null))
        assertEquals(1.5, DynamoValueCodec.toDouble(1.5))
        assertEquals(2.5, DynamoValueCodec.toDouble(2.5f))
        assertEquals(3.0, DynamoValueCodec.toDouble(3L))
        assertEquals(4.0, DynamoValueCodec.toDouble(4))
        assertEquals(5.0, DynamoValueCodec.toDouble(5.toShort()))
        assertEquals(6.0, DynamoValueCodec.toDouble(6.toByte()))
        assertEquals(1.0, DynamoValueCodec.toDouble(true))
        assertEquals(0.0, DynamoValueCodec.toDouble(false))
        assertEquals(66.0, DynamoValueCodec.toDouble('B'))
        assertTrue(DynamoValueCodec.toDouble("bad").isNaN())
        assertFailsWith<DynamoException> { DynamoValueCodec.toDouble(Any()) }

        assertFalse(DynamoValueCodec.toBoolean(null))
        assertFalse(DynamoValueCodec.toBoolean(0.toByte()))
        assertTrue(DynamoValueCodec.toBoolean(1.toByte()))
        assertFalse(DynamoValueCodec.toBoolean(0.toShort()))
        assertTrue(DynamoValueCodec.toBoolean(1.toShort()))
        assertFalse(DynamoValueCodec.toBoolean(0L))
        assertTrue(DynamoValueCodec.toBoolean(2L))
        assertFalse(DynamoValueCodec.toBoolean(0.0f))
        assertFalse(DynamoValueCodec.toBoolean(Float.NaN))
        assertTrue(DynamoValueCodec.toBoolean(1.5f))
        assertFalse(DynamoValueCodec.toBoolean(Double.NaN))
        assertTrue(DynamoValueCodec.toBoolean(2.5))
        assertTrue(DynamoValueCodec.toBoolean(Any()))

        assertEquals("null", DynamoValueCodec.toStringValue(null))
        assertEquals("abc", DynamoValueCodec.toStringValue("abc"))
        assertEquals("123", DynamoValueCodec.toStringValue(123))

        assertEquals("99", DynamoValueCodec.boxTyped(0L, 0.0, 99, DynamoType.Str))
        assertEquals("str", DynamoValueCodec.boxTyped(0L, 0.0, "str", DynamoType.Str))
        assertEquals("raw", DynamoValueCodec.boxTyped(0L, 0.0, "raw", DynamoType.Dynamic))

        assertEquals(Unit, DynamoValueCodec.coerceToType(123, DynamoType.Void))
        assertEquals(true, DynamoValueCodec.coerceToType(1, DynamoType.Bool))
        assertEquals(7, DynamoValueCodec.coerceToType(7L, DynamoType.I32))
        assertEquals(7L, DynamoValueCodec.coerceToType(7, DynamoType.I64))
        assertEquals(7.0, DynamoValueCodec.coerceToType(7, DynamoType.F64))
        assertEquals("7", DynamoValueCodec.coerceToType(7, DynamoType.Str))
        assertEquals("ok", DynamoValueCodec.coerceToType("ok", DynamoType.Nullable(DynamoType.Str)))
        val refObj = Any()
        assertSame(refObj, DynamoValueCodec.coerceToType(refObj, DynamoType.Dynamic))
        assertSame(refObj, DynamoValueCodec.coerceToType(refObj, DynamoType.ByRef(DynamoType.I64)))
        assertSame(refObj, DynamoValueCodec.coerceToType(refObj, DynamoType.Ref("Foo")))
        assertSame(refObj, DynamoValueCodec.coerceToType(refObj, DynamoType.ArrayOf(DynamoType.I64)))
        assertSame(refObj, DynamoValueCodec.coerceToType(refObj, DynamoType.FunctionType(emptyList(), DynamoType.Void)))

        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.JVM_JAVAC)
        assertEquals(1L, stats.jvmInvocations)

        val cause = IllegalStateException("root")
        val ex1 = DynamoException(null)
        assertNull(ex1.payload)
        assertEquals("Dynamo runtime exception", ex1.message)
        val ex2 = DynamoException(cause)
        assertSame(cause, ex2.cause)
    }

    @Test
    fun exercisesRuntimeHooksDefaultsAndCodecAdapterEdgeCases() {
        val hooks = SpiTestHooks()
        val rx = DynamoRegexDescriptor("a+", "g", DynamoRegexDialect.ECMASCRIPT)
        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.PACK, "N*", listOf("N*"))
        val art = DynamoPrecompiledArtifactDescriptor("tag", "key")
        assertSame(rx, hooks.resolvePrecompiledRegex(rx))
        assertSame(fmt, hooks.resolveFormatTemplate(fmt))
        assertSame(art, hooks.resolvePrecompiledArtifact(art))

        val foreignStr = CovForeignValue(strVal = "F")
        val foreignNum = CovForeignValue(longVal = 7L)
        assertEquals("a7F1", hooks.concatStrings(arrayOf("a", null, foreignNum, foreignStr, 1)))

        // matchesGuardType across every DynamoType branch
        assertTrue(hooks.matchesGuardType(null, DynamoType.Void))
        assertTrue(hooks.matchesGuardType(Unit, DynamoType.Void))
        assertFalse(hooks.matchesGuardType(1, DynamoType.Void))
        assertTrue(hooks.matchesGuardType(null, DynamoType.Dynamic))
        assertTrue(hooks.matchesGuardType(true, DynamoType.Bool))
        assertTrue(hooks.matchesGuardType(3.toByte(), DynamoType.I8))
        assertTrue(hooks.matchesGuardType(200.toUByte(), DynamoType.U8))
        assertTrue(hooks.matchesGuardType(200, DynamoType.U8))
        assertTrue(hooks.matchesGuardType(5.toByte(), DynamoType.U8))
        assertFalse(hooks.matchesGuardType(300, DynamoType.U8))
        assertTrue(hooks.matchesGuardType(10.toShort(), DynamoType.I16))
        assertTrue(hooks.matchesGuardType(10, DynamoType.I32))
        assertTrue(hooks.matchesGuardType(10L, DynamoType.I64))
        assertTrue(hooks.matchesGuardType(1.5f, DynamoType.F32))
        assertTrue(hooks.matchesGuardType(1.5, DynamoType.F64))
        assertTrue(hooks.matchesGuardType("s", DynamoType.Str))
        assertTrue(hooks.matchesGuardType(null, DynamoType.Nullable(DynamoType.I64)))
        assertTrue(hooks.matchesGuardType(1L, DynamoType.ByRef(DynamoType.I64)))
        assertFalse(hooks.matchesGuardType(null, DynamoType.ByRef(DynamoType.I64)))

        assertTrue(hooks.matchesGuardType(listOf(1), DynamoType.ArrayOf(DynamoType.I32)))
        assertTrue(hooks.matchesGuardType(arrayOf(1), DynamoType.ArrayOf(DynamoType.I32)))
        assertTrue(hooks.matchesGuardType(byteArrayOf(1), DynamoType.ArrayOf(DynamoType.I8)))
        assertTrue(hooks.matchesGuardType(shortArrayOf(1), DynamoType.ArrayOf(DynamoType.I16)))
        assertTrue(hooks.matchesGuardType(intArrayOf(1), DynamoType.ArrayOf(DynamoType.I32)))
        assertTrue(hooks.matchesGuardType(longArrayOf(1), DynamoType.ArrayOf(DynamoType.I64)))
        assertTrue(hooks.matchesGuardType(floatArrayOf(1f), DynamoType.ArrayOf(DynamoType.F32)))
        assertTrue(hooks.matchesGuardType(doubleArrayOf(1.0), DynamoType.ArrayOf(DynamoType.F64)))
        assertTrue(hooks.matchesGuardType(booleanArrayOf(true), DynamoType.ArrayOf(DynamoType.Bool)))
        assertFalse(hooks.matchesGuardType("not-arr", DynamoType.ArrayOf(DynamoType.I32)))

        assertTrue(hooks.matchesGuardType(mapOf("a" to 1), DynamoType.MapOf(DynamoType.Str, DynamoType.I32)))
        assertTrue(hooks.matchesGuardType(listOf(1, "a"), DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str))))
        assertFalse(hooks.matchesGuardType(listOf(1), DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str))))
        assertTrue(hooks.matchesGuardType("x", DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str))))
        assertTrue(hooks.matchesGuardType({ "ok" }, DynamoType.FunctionType(emptyList(), DynamoType.Str)))
        assertTrue(hooks.matchesGuardType(CovForeignValue(strVal = "s"), DynamoType.Str))

        val foo = CovNamedFoo()
        assertTrue(hooks.matchesGuardType(foo, DynamoType.Ref("CovNamedFoo")))
        assertTrue(hooks.matchesGuardType(foo, DynamoType.Ref("pkg.CovNamedFoo")))
        assertFalse(hooks.matchesGuardType(foo, DynamoType.Ref("Other")))
        assertFalse(hooks.matchesGuardType(null, DynamoType.Ref("CovNamedFoo")))
        assertTrue(hooks.matchesGuardType(foo, DynamoType.GenericRef("pkg.CovNamedFoo", listOf(DynamoType.I64))))
        assertFalse(hooks.matchesGuardType(foo, DynamoType.GenericRef("Other", emptyList())))
        assertFalse(hooks.matchesGuardType(null, DynamoType.GenericRef("CovNamedFoo", emptyList())))
        assertTrue(hooks.matchesGuardType(foo, DynamoType.TypeVar("T")))
        assertTrue(hooks.matchesGuardType(10L, DynamoType.TypeVar("T", listOf(DynamoType.I64))))
        assertFalse(hooks.matchesGuardType("x", DynamoType.TypeVar("T", listOf(DynamoType.I64))))

        // DynamoForeignValue default interface methods
        val minimalForeign = object : DynamoForeignValue {
            override val foreignLanguageTag = "min"
            override fun unwrapPrimitiveOrNull(): Any? = null
            override fun asForeignBool(): Boolean? = null
            override fun asForeignLong(): Long? = null
            override fun asForeignDouble(): Double? = null
            override fun asForeignString(): String? = null
        }
        assertNull(minimalForeign.asForeignBytes())
        assertNull(minimalForeign.asForeignList())
        assertNull(minimalForeign.asForeignMap())
        assertNull(minimalForeign.asForeignShapeObject())
        assertNull(minimalForeign.asForeignCallable())

        // DynamoValueAdapter edge cases
        val nested = CovForeignValue(prim = CovForeignValue(prim = "deep"))
        assertEquals("deep", DynamoValueAdapter.toHostValue(nested))
        val selfPrim = object : DynamoForeignValue {
            override val foreignLanguageTag = "self"
            override fun unwrapPrimitiveOrNull(): Any = this
            override fun asForeignBool(): Boolean? = null
            override fun asForeignLong(): Long? = null
            override fun asForeignDouble(): Double? = null
            override fun asForeignString(): String? = null
        }
        assertSame(selfPrim, DynamoValueAdapter.toHostValue(selfPrim))
        assertEquals(3.5, DynamoValueAdapter.toHostValue(CovForeignValue(longVal = 3L, doubleVal = 3.5)))
        assertEquals(7L, DynamoValueAdapter.toHostValue(CovForeignValue(longVal = 7L, doubleVal = null)))
        assertEquals(2.25, DynamoValueAdapter.toHostValue(CovForeignValue(longVal = null, doubleVal = 2.25)))
        assertSame(minimalForeign, DynamoValueAdapter.toHostValue(minimalForeign))

        assertNull(DynamoValueAdapter.toListOrNull(null))
        assertEquals(listOf(1, 2), DynamoValueAdapter.toListOrNull(listOf(1, 2)))
        assertEquals(listOf(1, 2), DynamoValueAdapter.toListOrNull(arrayOf(1, 2)))
        assertEquals(listOf(1, 2), DynamoValueAdapter.toListOrNull(setOf(1, 2)))
        assertEquals(listOf(9), DynamoValueAdapter.toListOrNull(CovForeignValue(prim = listOf(9))))
        assertNull(DynamoValueAdapter.toListOrNull(CovForeignValue(prim = 123)))
        assertNull(DynamoValueAdapter.toListOrNull(123))

        assertNull(DynamoValueAdapter.toMapOrNull(null))
        assertEquals(mapOf("1" to "a"), DynamoValueAdapter.toMapOrNull(mapOf(1 to "a", null to "skip")))
        val mapShape = CovMapShape(1, mutableMapOf("m" to 42))
        val resolvedShapeMap = DynamoValueAdapter.toMapOrNull(CovForeignValue(shapeVal = mapShape))
        assertSame(mapShape, resolvedShapeMap)
        assertEquals(42, resolvedShapeMap?.get("m"))
        assertEquals(mapOf<String, Any?>("p" to 1), DynamoValueAdapter.toMapOrNull(CovForeignValue(prim = mapOf("p" to 1))))
        assertNull(DynamoValueAdapter.toMapOrNull(CovForeignValue(prim = 123)))
        assertNull(DynamoValueAdapter.toMapOrNull(123))

        assertNull(DynamoValueAdapter.toCallableOrNull(null))
        val fn0 = DynamoValueAdapter.toCallableOrNull(CovForeignValue(prim = { "primFn" }))
        assertEquals("primFn", fn0!!.call())
        assertNull(DynamoValueAdapter.toCallableOrNull(CovForeignValue(prim = 123)))
        assertNull(DynamoValueAdapter.toCallableOrNull(123))

        // DynamoValueCodec unsigned + foreign fallback paths + boxTyped on all remaining types
        assertEquals(1u.toLong(), DynamoValueCodec.toLong(1.toUByte()))
        assertEquals(2u.toLong(), DynamoValueCodec.toLong(2.toUShort()))
        assertEquals(3L, DynamoValueCodec.toLong(3u))
        assertEquals(4L, DynamoValueCodec.toLong(4uL))
        assertEquals(5L, DynamoValueCodec.toLong(CovForeignValue(prim = 5L)))
        assertEquals(6L, DynamoValueCodec.toLong(CovForeignValue(doubleVal = 6.9)))
        assertEquals(1L, DynamoValueCodec.toLong(CovForeignValue(boolVal = true)))
        assertEquals(0L, DynamoValueCodec.toLong(CovForeignValue(boolVal = false)))
        assertEquals(77L, DynamoValueCodec.toLong(CovForeignValue(strVal = "77")))
        assertFailsWith<DynamoException> { DynamoValueCodec.toLong(minimalForeign) }

        assertEquals(1.0, DynamoValueCodec.toDouble(1.toUByte()))
        assertEquals(2.0, DynamoValueCodec.toDouble(2.toUShort()))
        assertEquals(3.0, DynamoValueCodec.toDouble(3u))
        assertEquals(4.0, DynamoValueCodec.toDouble(4uL))
        assertEquals(5.5, DynamoValueCodec.toDouble(CovForeignValue(prim = 5.5)))
        assertEquals(6.0, DynamoValueCodec.toDouble(CovForeignValue(longVal = 6L)))
        assertEquals(1.0, DynamoValueCodec.toDouble(CovForeignValue(boolVal = true)))
        assertEquals(0.0, DynamoValueCodec.toDouble(CovForeignValue(boolVal = false)))
        assertEquals(8.5, DynamoValueCodec.toDouble(CovForeignValue(strVal = "8.5")))
        assertFailsWith<DynamoException> { DynamoValueCodec.toDouble(minimalForeign) }

        assertTrue(DynamoValueCodec.toBool(1.toUByte()))
        assertFalse(DynamoValueCodec.toBool(0.toUByte()))
        assertTrue(DynamoValueCodec.toBool(1.toUShort()))
        assertFalse(DynamoValueCodec.toBool(0.toUShort()))
        assertTrue(DynamoValueCodec.toBool(1u))
        assertFalse(DynamoValueCodec.toBool(0u))
        assertTrue(DynamoValueCodec.toBool(1uL))
        assertFalse(DynamoValueCodec.toBool(0uL))
        assertTrue(DynamoValueCodec.toBool(CovForeignValue(prim = true)))
        assertTrue(DynamoValueCodec.toBool(CovForeignValue(longVal = 2L)))
        assertFalse(DynamoValueCodec.toBool(CovForeignValue(longVal = 0L)))
        assertTrue(DynamoValueCodec.toBool(CovForeignValue(doubleVal = 1.5)))
        assertFalse(DynamoValueCodec.toBool(CovForeignValue(doubleVal = Double.NaN)))
        assertTrue(DynamoValueCodec.toBool(CovForeignValue(strVal = "ok")))
        assertFalse(DynamoValueCodec.toBool(CovForeignValue(strVal = "")))
        assertTrue(DynamoValueCodec.toBool(minimalForeign))

        assertEquals("x", DynamoValueCodec.asStringOrNull(CovForeignValue(prim = "x")))
        assertNull(DynamoValueCodec.asStringOrNull(selfPrim))
        assertEquals(true, DynamoValueCodec.asBooleanOrNull(CovForeignValue(prim = true)))
        assertNull(DynamoValueCodec.asBooleanOrNull(selfPrim))
        assertEquals("p", DynamoValueCodec.toStringValue(CovForeignValue(prim = "p")))
        assertEquals("9", DynamoValueCodec.toStringValue(CovForeignValue(longVal = 9L)))
        assertEquals("2.5", DynamoValueCodec.toStringValue(CovForeignValue(doubleVal = 2.5)))
        assertEquals("true", DynamoValueCodec.toStringValue(CovForeignValue(boolVal = true)))
        assertEquals(minimalForeign.toString(), DynamoValueCodec.toStringValue(minimalForeign))

        val obj = Any()
        for (t in listOf(
            DynamoType.Ref("A"),
            DynamoType.GenericRef("A", emptyList()),
            DynamoType.Union(listOf(DynamoType.I64)),
            DynamoType.ArrayOf(DynamoType.I64),
            DynamoType.MapOf(DynamoType.Str, DynamoType.I64),
            DynamoType.Tuple(listOf(DynamoType.I64)),
            DynamoType.Nullable(DynamoType.I64),
            DynamoType.ByRef(DynamoType.I64),
            DynamoType.TypeVar("T"),
            DynamoType.FunctionType(emptyList(), DynamoType.Void)
        )) {
            assertSame(obj, DynamoValueCodec.boxTyped(0L, 0.0, obj, t))
        }
    }

    @Test
    fun exercisesAllDynamoDefaultRuntimeHooksAndStackTraceSupportPaths() {
        val hooks = DynamoDefaultRuntimeHooks.INSTANCE

        // Float/Double binary ops + unsupported
        assertEquals(5.5, hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 2.5, 3L))
        assertEquals(-0.5, hooks.dynamicBinary(DynamoOpcode.DYN_SUB, 2.5f, 3L))
        assertEquals(7.5, hooks.dynamicBinary(DynamoOpcode.DYN_MUL, 2.5, 3L))
        assertEquals(2.5, hooks.dynamicBinary(DynamoOpcode.DYN_DIV, 5.0, 2L))
        assertEquals(1.5, hooks.dynamicBinary(DynamoOpcode.DYN_MOD, 5.5, 2L))
        assertEquals(8.0, hooks.dynamicBinary(DynamoOpcode.DYN_POW, 2L, 3L))
        assertFailsWith<UnsupportedOperationException> {
            hooks.dynamicBinary(DynamoOpcode.DYN_BIT_AND, 1.5, 2.0)
        }

        // Integer binary ops + unsupported
        assertEquals(10L, hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 7L, 3L))
        assertEquals(4L, hooks.dynamicBinary(DynamoOpcode.DYN_SUB, 7L, 3L))
        assertEquals(21L, hooks.dynamicBinary(DynamoOpcode.DYN_MUL, 7L, 3L))
        assertEquals(2L, hooks.dynamicBinary(DynamoOpcode.DYN_DIV, 7L, 3L))
        assertEquals(1L, hooks.dynamicBinary(DynamoOpcode.DYN_MOD, 7L, 3L))
        assertEquals(2L, hooks.dynamicBinary(DynamoOpcode.DYN_BIT_AND, 6L, 3L))
        assertEquals(7L, hooks.dynamicBinary(DynamoOpcode.DYN_BIT_OR, 4L, 3L))
        assertEquals(5L, hooks.dynamicBinary(DynamoOpcode.DYN_BIT_XOR, 6L, 3L))
        assertEquals(16L, hooks.dynamicBinary(DynamoOpcode.DYN_SHL, 2L, 3L))
        assertEquals(2L, hooks.dynamicBinary(DynamoOpcode.DYN_SHR, 16L, 3L))
        assertEquals((-16L ushr 2), hooks.dynamicBinary(DynamoOpcode.DYN_USHR, -16L, 2L))
        assertFailsWith<UnsupportedOperationException> {
            hooks.dynamicBinary(DynamoOpcode.NOP, 1L, 2L)
        }

        // Compare ops + unsupported
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_EQ, 5L, 5L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_EQ, "a", "a"))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_NE, 5L, 6L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_NE, 5L, 6L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_LT, 1L, 2L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_LE, 2L, 2L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_GT, 3L, 2L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_GE, 3L, 3L))
        assertEquals(-1, hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 1L, 2L))
        assertFailsWith<UnsupportedOperationException> {
            hooks.dynamicCompare(DynamoOpcode.NOP, 1L, 2L)
        }

        // Unary ops + unsupported
        assertEquals(-2.5, hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 2.5))
        assertEquals(-1.5, hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 1.5f))
        assertEquals(-5L, hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 5L))
        assertEquals(2.5, hooks.dynamicUnary(DynamoOpcode.DYN_POS, 2.5))
        assertEquals(1.5, hooks.dynamicUnary(DynamoOpcode.DYN_POS, 1.5f))
        assertEquals(5L, hooks.dynamicUnary(DynamoOpcode.DYN_POS, 5L))
        assertEquals(5L.inv(), hooks.dynamicUnary(DynamoOpcode.DYN_BIT_NOT, 5L))
        assertEquals(true, hooks.dynamicUnary(DynamoOpcode.DYN_NOT, 0L))
        assertFailsWith<UnsupportedOperationException> {
            hooks.dynamicUnary(DynamoOpcode.NOP, 1L)
        }

        assertEquals("ab", hooks.dynamicConcat("a", "b"))
        assertTrue(hooks.isTruthy("yes"))
        assertEquals("null", hooks.typeOf(null))
        assertEquals("boolean", hooks.typeOf(true))
        assertEquals("number", hooks.typeOf(1.5f))
        assertEquals("object", hooks.typeOf(CovNamedFoo()))
        assertTrue(hooks.instanceOf(CovNamedFoo(), null, "CovNamedFoo"))
        assertTrue(hooks.instanceOf(CovNamedFoo(), null, "pkg.CovNamedFoo"))
        assertTrue(hooks.instanceOf(CovNamedFoo(), "CovNamedFoo", null))
        assertFalse(hooks.instanceOf(null, null, "CovNamedFoo"))
        assertFalse(hooks.instanceOf(CovNamedFoo(), 123, "Other"))
        assertEquals(42L, hooks.cast("42", DynamoType.I64))

        // Properties on shape (present + missing slot fallback), Map, plain object, null
        val shape = SpiTestShape(1, mapOf("slotProp" to 0), arrayOf("slotVal"))
        assertEquals("slotVal", hooks.getProperty(shape, "slotProp"))
        hooks.setProperty(shape, "slotProp", "updated")
        assertEquals("updated", hooks.getProperty(shape, "slotProp"))
        hooks.setProperty(shape, "extra", 99)
        assertEquals(99, hooks.getProperty(shape, "extra"))
        assertNull(hooks.getProperty(null, "x"))
        hooks.setProperty(null, "x", 1)
        assertFalse(hooks.deleteProperty(null, "x"))

        val mapObj = hooks.newObject(null) as MutableMap<*, *>
        hooks.setProperty(mapObj, "k", "v")
        assertEquals("v", hooks.getProperty(mapObj, "k"))
        assertTrue(hooks.deleteProperty(mapObj, "k"))

        // Indices on MutableList, Array, ByteArray, IntArray, LongArray, DoubleArray, Map, plain object, null
        assertNull(hooks.getIndex(null, 0))
        hooks.setIndex(null, 0, 1)
        assertFalse(hooks.deleteIndex(null, 0))

        @Suppress("UNCHECKED_CAST")
        val list = hooks.newArray(arrayOf("a", "b")) as MutableList<Any?>
        hooks.setIndex(list, 1, "z")
        assertEquals("z", hooks.getIndex(list, 1))
        assertTrue(hooks.deleteIndex(list, 1))
        assertNull(list[1])
        assertFalse(hooks.deleteIndex(list, 99))

        val arr = arrayOf<Any?>(1, 2)
        hooks.setIndex(arr, 0, 10)
        assertEquals(10, hooks.getIndex(arr, 0))
        val bytes = byteArrayOf(1, 2)
        hooks.setIndex(bytes, 0, 9L)
        assertEquals(9.toByte(), hooks.getIndex(bytes, 0))
        val ints = intArrayOf(1, 2)
        hooks.setIndex(ints, 0, 8L)
        assertEquals(8, hooks.getIndex(ints, 0))
        val longs = longArrayOf(1L, 2L)
        hooks.setIndex(longs, 0, 7)
        assertEquals(7L, hooks.getIndex(longs, 0))
        val doubles = doubleArrayOf(1.0, 2.0)
        hooks.setIndex(doubles, 0, 6.5)
        assertEquals(6.5, hooks.getIndex(doubles, 0))
        val idxMap = linkedMapOf<Any?, Any?>("a" to 1)
        hooks.setIndex(idxMap, "b", 2)
        assertEquals(2, hooks.getIndex(idxMap, "b"))
        assertTrue(hooks.deleteIndex(idxMap, "b"))

        // Calls, closures, cells, exceptions, await
        assertFailsWith<UnsupportedOperationException> { hooks.callDirect("missing", emptyArray()) }
        assertFailsWith<UnsupportedOperationException> { hooks.callMethod(Any(), "missing", emptyArray()) }
        assertFailsWith<UnsupportedOperationException> { hooks.callDynamic("not-callable", null, emptyArray()) }
        assertFailsWith<UnsupportedOperationException> { hooks.construct("not-callable", emptyArray()) }
        assertFailsWith<UnsupportedOperationException> { hooks.newInstance("MissingCls", emptyArray()) }

        val fnDecl = DynamoFunctionDecl("c", "c", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        val closure = hooks.createClosure(fnDecl, emptyArray()) { a -> a.size }
        @Suppress("UNCHECKED_CAST")
        assertEquals(2, (closure as (Array<Any?>) -> Any?).invoke(arrayOf(1, 2)))
        assertEquals(1, hooks.construct(closure, arrayOf("x")))
        val targetWithMethod = mutableMapOf<String, Any?>("fn" to closure)
        assertEquals(2, hooks.callMethod(targetWithMethod, "fn", arrayOf(1, 2)))

        val arrCell = arrayOf<Any?>("v1")
        assertEquals("v1", hooks.loadCell(arrCell))
        hooks.storeCell(arrCell, "v2")
        assertEquals("v2", hooks.loadCell(arrCell))
        assertEquals("raw", hooks.loadCell("raw"))

        val wrappedPayload = hooks.wrapException(DynamoException("pay"))
        assertEquals("pay", wrappedPayload)
        val plainErr = IllegalStateException("plain")
        assertSame(plainErr, hooks.wrapException(plainErr))
        assertSame(plainErr, hooks.toThrowable(plainErr))
        assertTrue(hooks.toThrowable("str") is DynamoException)
        assertTrue(hooks.matchesExceptionType(CovNamedFoo(), null))
        assertFalse(hooks.matchesExceptionType(null, "CovNamedFoo"))
        assertTrue(hooks.matchesExceptionType(CovNamedFoo(), "CovNamedFoo"))
        assertTrue(hooks.matchesExceptionType(CovNamedFoo(), "pkg.CovNamedFoo"))
        assertEquals("val", hooks.awaitValue("val"))

        // StackTraceSupport capacity growth, default line, clear, format, and DynamoException.withStackTrace
        val trace = DynamoStackTraceSupport(initialCapacity = 8)
        for (i in 0 until 12) {
            trace.pushFrame(null, "f$i")
        }
        assertEquals(12, trace.depth())
        val snap = trace.snapshot()
        assertEquals("f11 (<unknown>)", snap[0].toString())
        assertEquals("f0 (<unknown>)", snap[11].format())
        trace.clear()
        assertEquals(0, trace.depth())

        val lineNoClass = DynamoStackTraceLine(functionName = "top", sourceFile = "a.js", line = 5)
        assertEquals("top (a.js:5)", lineNoClass.toString())
        val lineInstance = DynamoStackTraceLine(
            functionName = "m",
            className = "C",
            namespace = "ns",
            sourceFile = "C.php",
            line = 9,
            isStatic = false
        )
        assertEquals("ns.C->m (C.php:9)", lineInstance.toString())

        val ex = DynamoException("e")
        assertSame(ex, ex.withStackTrace(emptyList()))
        val exWithTrace = ex.withStackTrace(snap)
        assertSame(exWithTrace, exWithTrace.withStackTrace(snap))

        // ExecutionStats and default CompiledFunction/Module params
        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
        stats.recordInvocation(DynamoExecutionTier.JVM_BYTECODE)
        stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
        assertEquals(3L, stats.totalInvocations())
        stats.reset()
        assertEquals(0L, stats.totalInvocations())

        val cf = CovCompiledFn(fnDecl)
        assertEquals(0, cf.invoke())
        val cm = CovCompiledMod(DynamoModule("m"))
        assertEquals(0, cm.invokeFunction("x"))
    }
}
