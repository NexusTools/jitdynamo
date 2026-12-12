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
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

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

@JestSuite
val dynamoSpiCoverageTestSuite = jestSuite("DynamoSpiCoverageTest") {
    it("exercisesAllPolymorphicIcBranchesAndLookupPaths") {
        val hooks = SpiTestHooks()
        val ic = DynamoPolymorphicIC("prop")

        expect(ic.lookupSlot(1)).toBe(-1)
        ic.recordShape(1, -1) // negative slot ignored
        expect(ic.state).toBe(DynamoPolymorphicIC.State.UNINITIALIZED)

        ic.recordShape(10, 0)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MONOMORPHIC)
        expect(ic.lookupSlot(10)).toBe(0)
        expect(ic.lookupSlot(99)).toBe(-1)

        // Duplicate shape updates slot without increasing entryCount
        ic.recordShape(10, 2)
        expect(ic.entryCount).toBe(1)
        expect(ic.lookupSlot(10)).toBe(2)
        expect(ic.snapshotEntries()).toEqual(listOf(10 to 2))

        // Non-shape fallback for getProperty and setProperty
        ic.setProperty("not-a-shape", "fallbackVal", hooks)
        expect(hooks.setCalls).toBe(1)
        expect(ic.getProperty("not-a-shape", hooks)).toBe("fallbackVal")
        expect(hooks.getCalls).toBe(1)

        // Shape without matching slot falls back to hooks
        val missingPropShape = SpiTestShape(20, emptyMap(), emptyArray())
        ic.setProperty(missingPropShape, 77, hooks)
        expect(hooks.setCalls).toBe(2)
        expect(ic.getProperty(missingPropShape, hooks)).toBe(77)
        expect(hooks.getCalls).toBe(2)
        expect(ic.entryCount).toBe(1)

        // setProperty miss -> resolve -> record -> hit
        val setTarget = SpiTestShape(30, mapOf("prop" to 0), arrayOf(0))
        ic.setProperty(setTarget, 555, hooks)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.POLYMORPHIC)
        expect(setTarget.readDynamoSlot(0)).toBe(555)
        ic.setProperty(setTarget, 666, hooks)
        expect(setTarget.readDynamoSlot(0)).toBe(666)
        expect(setTarget.resolves).toBe(1)

        // Fill up to 4 entries then go MEGAMORPHIC
        ic.recordShape(40, 0)
        ic.recordShape(50, 0)
        expect(ic.entryCount).toBe(4)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.POLYMORPHIC)
        ic.recordShape(60, 0)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(ic.lookupSlot(10)).toBe(-1)
        ic.recordShape(70, 0) // ignored when megamorphic
        expect(ic.entryCount).toBe(4)

        // setProperty when megamorphic goes straight to hooks
        ic.setProperty(setTarget, 777, hooks)
        expect(setTarget.readDynamoSlot(0)).toBe(777)
        expect(hooks.setCalls).toBe(3)

        // Separate IC reaching MEGAMORPHIC directly via 5th shape inside setProperty()
        val setIc = DynamoPolymorphicIC("prop")
        for (sid in 1..4) {
            setIc.setProperty(SpiTestShape(sid, mapOf("prop" to 0), arrayOf(0)), sid, hooks)
        }
        expect(setIc.entryCount).toBe(4)
        expect(setIc.state).toBe(DynamoPolymorphicIC.State.POLYMORPHIC)
        val fifth = SpiTestShape(5, mapOf("prop" to 0), arrayOf(0))
        setIc.setProperty(fifth, 500, hooks)
        expect(setIc.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(fifth.readDynamoSlot(0)).toBe(500)
    }

    it("exercisesAllValueCodecConversionsAndSpiModels") {
        expect(DynamoValueCodec.toLong(null)).toBe(0L)
        expect(DynamoValueCodec.toLong(5.toByte())).toBe(5L)
        expect(DynamoValueCodec.toLong(6.toShort())).toBe(6L)
        expect(DynamoValueCodec.toLong(7)).toBe(7L)
        expect(DynamoValueCodec.toLong(8L)).toBe(8L)
        expect(DynamoValueCodec.toLong(true)).toBe(1L)
        expect(DynamoValueCodec.toLong(false)).toBe(0L)
        expect(DynamoValueCodec.toLong(9.7f)).toBe(9L)
        expect(DynamoValueCodec.toLong(10.9)).toBe(10L)
        expect(DynamoValueCodec.toLong('A')).toBe(65L)
        expect(DynamoValueCodec.toLong("12.8")).toBe(12L)
        expect(DynamoValueCodec.toLong("not-a-num")).toBe(0L)
        expect(DynamoValueCodec.toInt("42")).toBe(42)
        expect { DynamoValueCodec.toLong(Any()) }.toThrow(DynamoException::class)

        expect(DynamoValueCodec.toDouble(null)).toBe(0.0)
        expect(DynamoValueCodec.toDouble(1.5)).toBe(1.5)
        expect(DynamoValueCodec.toDouble(2.5f)).toBe(2.5)
        expect(DynamoValueCodec.toDouble(3L)).toBe(3.0)
        expect(DynamoValueCodec.toDouble(4)).toBe(4.0)
        expect(DynamoValueCodec.toDouble(5.toShort())).toBe(5.0)
        expect(DynamoValueCodec.toDouble(6.toByte())).toBe(6.0)
        expect(DynamoValueCodec.toDouble(true)).toBe(1.0)
        expect(DynamoValueCodec.toDouble(false)).toBe(0.0)
        expect(DynamoValueCodec.toDouble('B')).toBe(66.0)
        expect(DynamoValueCodec.toDouble("bad").isNaN()).toBe(true)
        expect { DynamoValueCodec.toDouble(Any()) }.toThrow(DynamoException::class)

        expect(DynamoValueCodec.toBoolean(null)).toBe(false)
        expect(DynamoValueCodec.toBoolean(0.toByte())).toBe(false)
        expect(DynamoValueCodec.toBoolean(1.toByte())).toBe(true)
        expect(DynamoValueCodec.toBoolean(0.toShort())).toBe(false)
        expect(DynamoValueCodec.toBoolean(1.toShort())).toBe(true)
        expect(DynamoValueCodec.toBoolean(0L)).toBe(false)
        expect(DynamoValueCodec.toBoolean(2L)).toBe(true)
        expect(DynamoValueCodec.toBoolean(0.0f)).toBe(false)
        expect(DynamoValueCodec.toBoolean(Float.NaN)).toBe(false)
        expect(DynamoValueCodec.toBoolean(1.5f)).toBe(true)
        expect(DynamoValueCodec.toBoolean(Double.NaN)).toBe(false)
        expect(DynamoValueCodec.toBoolean(2.5)).toBe(true)
        expect(DynamoValueCodec.toBoolean(Any())).toBe(true)

        expect(DynamoValueCodec.toStringValue(null)).toBe("null")
        expect(DynamoValueCodec.toStringValue("abc")).toBe("abc")
        expect(DynamoValueCodec.toStringValue(123)).toBe("123")

        expect(DynamoValueCodec.boxTyped(0L, 0.0, 99, DynamoType.Str)).toBe("99")
        expect(DynamoValueCodec.boxTyped(0L, 0.0, "str", DynamoType.Str)).toBe("str")
        expect(DynamoValueCodec.boxTyped(0L, 0.0, "raw", DynamoType.Dynamic)).toBe("raw")

        expect(DynamoValueCodec.coerceToType(123, DynamoType.Void)).toBe(Unit)
        expect(DynamoValueCodec.coerceToType(1, DynamoType.Bool)).toBe(true)
        expect(DynamoValueCodec.coerceToType(7L, DynamoType.I32)).toBe(7)
        expect(DynamoValueCodec.coerceToType(7, DynamoType.I64)).toBe(7L)
        expect(DynamoValueCodec.coerceToType(7, DynamoType.F64)).toBe(7.0)
        expect(DynamoValueCodec.coerceToType(7, DynamoType.Str)).toBe("7")
        expect(DynamoValueCodec.coerceToType("ok", DynamoType.Nullable(DynamoType.Str))).toBe("ok")
        val refObj = Any()
        expect(DynamoValueCodec.coerceToType(refObj, DynamoType.Dynamic)).toBe(refObj)
        expect(DynamoValueCodec.coerceToType(refObj, DynamoType.ByRef(DynamoType.I64))).toBe(refObj)
        expect(DynamoValueCodec.coerceToType(refObj, DynamoType.Ref("Foo"))).toBe(refObj)
        expect(DynamoValueCodec.coerceToType(refObj, DynamoType.ArrayOf(DynamoType.I64))).toBe(refObj)
        expect(DynamoValueCodec.coerceToType(refObj, DynamoType.FunctionType(emptyList(), DynamoType.Void))).toBe(refObj)

        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.JVM_JAVAC)
        expect(stats.jvmInvocations).toBe(1L)

        val cause = IllegalStateException("root")
        val ex1 = DynamoException(null)
        expect(ex1.payload).toBeNull()
        expect(ex1.message).toBe("Dynamo runtime exception")
        val ex2 = DynamoException(cause)
        expect(ex2.cause).toBe(cause)
    }

    it("exercisesRuntimeHooksDefaultsAndCodecAdapterEdgeCases") {
        val hooks = SpiTestHooks()
        val rx = DynamoRegexDescriptor("a+", "g", DynamoRegexDialect.ECMASCRIPT)
        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.PACK, "N*", listOf("N*"))
        val art = DynamoPrecompiledArtifactDescriptor("tag", "key")
        expect(hooks.resolvePrecompiledRegex(rx)).toBe(rx)
        expect(hooks.resolveFormatTemplate(fmt)).toBe(fmt)
        expect(hooks.resolvePrecompiledArtifact(art)).toBe(art)

        val foreignStr = CovForeignValue(strVal = "F")
        val foreignNum = CovForeignValue(longVal = 7L)
        expect(hooks.concatStrings(arrayOf("a", null, foreignNum, foreignStr, 1))).toBe("a7F1")

        // matchesGuardType across every DynamoType branch
        expect(hooks.matchesGuardType(null, DynamoType.Void)).toBe(true)
        expect(hooks.matchesGuardType(Unit, DynamoType.Void)).toBe(true)
        expect(hooks.matchesGuardType(1, DynamoType.Void)).toBe(false)
        expect(hooks.matchesGuardType(null, DynamoType.Dynamic)).toBe(true)
        expect(hooks.matchesGuardType(true, DynamoType.Bool)).toBe(true)
        expect(hooks.matchesGuardType(3.toByte(), DynamoType.I8)).toBe(true)
        expect(hooks.matchesGuardType(200.toUByte(), DynamoType.U8)).toBe(true)
        expect(hooks.matchesGuardType(200, DynamoType.U8)).toBe(true)
        expect(hooks.matchesGuardType(5.toByte(), DynamoType.U8)).toBe(true)
        expect(hooks.matchesGuardType(300, DynamoType.U8)).toBe(false)
        expect(hooks.matchesGuardType(10.toShort(), DynamoType.I16)).toBe(true)
        expect(hooks.matchesGuardType(10, DynamoType.I32)).toBe(true)
        expect(hooks.matchesGuardType(10L, DynamoType.I64)).toBe(true)
        expect(hooks.matchesGuardType(1.5f, DynamoType.F32)).toBe(true)
        expect(hooks.matchesGuardType(1.5, DynamoType.F64)).toBe(true)
        expect(hooks.matchesGuardType("s", DynamoType.Str)).toBe(true)
        expect(hooks.matchesGuardType(null, DynamoType.Nullable(DynamoType.I64))).toBe(true)
        expect(hooks.matchesGuardType(1L, DynamoType.ByRef(DynamoType.I64))).toBe(true)
        expect(hooks.matchesGuardType(null, DynamoType.ByRef(DynamoType.I64))).toBe(false)

        expect(hooks.matchesGuardType(listOf(1), DynamoType.ArrayOf(DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType(arrayOf(1), DynamoType.ArrayOf(DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType(byteArrayOf(1), DynamoType.ArrayOf(DynamoType.I8))).toBe(true)
        expect(hooks.matchesGuardType(shortArrayOf(1), DynamoType.ArrayOf(DynamoType.I16))).toBe(true)
        expect(hooks.matchesGuardType(intArrayOf(1), DynamoType.ArrayOf(DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType(longArrayOf(1), DynamoType.ArrayOf(DynamoType.I64))).toBe(true)
        expect(hooks.matchesGuardType(floatArrayOf(1f), DynamoType.ArrayOf(DynamoType.F32))).toBe(true)
        expect(hooks.matchesGuardType(doubleArrayOf(1.0), DynamoType.ArrayOf(DynamoType.F64))).toBe(true)
        expect(hooks.matchesGuardType(booleanArrayOf(true), DynamoType.ArrayOf(DynamoType.Bool))).toBe(true)
        expect(hooks.matchesGuardType("not-arr", DynamoType.ArrayOf(DynamoType.I32))).toBe(false)

        expect(hooks.matchesGuardType(mapOf("a" to 1), DynamoType.MapOf(DynamoType.Str, DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType(listOf(1, "a"), DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))).toBe(true)
        expect(hooks.matchesGuardType(listOf(1), DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))).toBe(false)
        expect(hooks.matchesGuardType("x", DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)))).toBe(true)
        expect(hooks.matchesGuardType({ "ok" }, DynamoType.FunctionType(emptyList(), DynamoType.Str))).toBe(true)
        expect(hooks.matchesGuardType(CovForeignValue(strVal = "s"), DynamoType.Str)).toBe(true)

        val foo = CovNamedFoo()
        expect(hooks.matchesGuardType(foo, DynamoType.Ref("CovNamedFoo"))).toBe(true)
        expect(hooks.matchesGuardType(foo, DynamoType.Ref("pkg.CovNamedFoo"))).toBe(true)
        expect(hooks.matchesGuardType(foo, DynamoType.Ref("Other"))).toBe(false)
        expect(hooks.matchesGuardType(null, DynamoType.Ref("CovNamedFoo"))).toBe(false)
        expect(hooks.matchesGuardType(foo, DynamoType.GenericRef("pkg.CovNamedFoo", listOf(DynamoType.I64)))).toBe(true)
        expect(hooks.matchesGuardType(foo, DynamoType.GenericRef("Other", emptyList()))).toBe(false)
        expect(hooks.matchesGuardType(null, DynamoType.GenericRef("CovNamedFoo", emptyList()))).toBe(false)
        expect(hooks.matchesGuardType(foo, DynamoType.TypeVar("T"))).toBe(true)
        expect(hooks.matchesGuardType(10L, DynamoType.TypeVar("T", listOf(DynamoType.I64)))).toBe(true)
        expect(hooks.matchesGuardType("x", DynamoType.TypeVar("T", listOf(DynamoType.I64)))).toBe(false)

        // DynamoForeignValue default interface methods
        val minimalForeign = object : DynamoForeignValue {
            override val foreignLanguageTag = "min"
            override fun unwrapPrimitiveOrNull(): Any? = null
            override fun asForeignBool(): Boolean? = null
            override fun asForeignLong(): Long? = null
            override fun asForeignDouble(): Double? = null
            override fun asForeignString(): String? = null
        }
        expect(minimalForeign.asForeignBytes()).toBeNull()
        expect(minimalForeign.asForeignList()).toBeNull()
        expect(minimalForeign.asForeignMap()).toBeNull()
        expect(minimalForeign.asForeignShapeObject()).toBeNull()
        expect(minimalForeign.asForeignCallable()).toBeNull()

        // DynamoValueAdapter edge cases
        val nested = CovForeignValue(prim = CovForeignValue(prim = "deep"))
        expect(DynamoValueAdapter.toHostValue(nested)).toBe("deep")
        val selfPrim = object : DynamoForeignValue {
            override val foreignLanguageTag = "self"
            override fun unwrapPrimitiveOrNull(): Any = this
            override fun asForeignBool(): Boolean? = null
            override fun asForeignLong(): Long? = null
            override fun asForeignDouble(): Double? = null
            override fun asForeignString(): String? = null
        }
        expect(DynamoValueAdapter.toHostValue(selfPrim)).toBe(selfPrim)
        expect(DynamoValueAdapter.toHostValue(CovForeignValue(longVal = 3L, doubleVal = 3.5))).toBe(3.5)
        expect(DynamoValueAdapter.toHostValue(CovForeignValue(longVal = 7L, doubleVal = null))).toBe(7L)
        expect(DynamoValueAdapter.toHostValue(CovForeignValue(longVal = null, doubleVal = 2.25))).toBe(2.25)
        expect(DynamoValueAdapter.toHostValue(minimalForeign)).toBe(minimalForeign)

        expect(DynamoValueAdapter.toListOrNull(null)).toBeNull()
        expect(DynamoValueAdapter.toListOrNull(listOf(1, 2))).toEqual(listOf(1, 2))
        expect(DynamoValueAdapter.toListOrNull(arrayOf(1, 2))).toEqual(listOf(1, 2))
        expect(DynamoValueAdapter.toListOrNull(setOf(1, 2))).toEqual(listOf(1, 2))
        expect(DynamoValueAdapter.toListOrNull(CovForeignValue(prim = listOf(9)))).toEqual(listOf(9))
        expect(DynamoValueAdapter.toListOrNull(CovForeignValue(prim = 123))).toBeNull()
        expect(DynamoValueAdapter.toListOrNull(123)).toBeNull()

        expect(DynamoValueAdapter.toMapOrNull(null)).toBeNull()
        expect(DynamoValueAdapter.toMapOrNull(mapOf(1 to "a", null to "skip"))).toEqual(mapOf("1" to "a"))
        val mapShape = CovMapShape(1, mutableMapOf("m" to 42))
        val resolvedShapeMap = DynamoValueAdapter.toMapOrNull(CovForeignValue(shapeVal = mapShape))
        expect(resolvedShapeMap).toBe(mapShape)
        expect(resolvedShapeMap?.get("m")).toBe(42)
        expect(DynamoValueAdapter.toMapOrNull(CovForeignValue(prim = mapOf("p" to 1)))).toEqual(mapOf<String, Any?>("p" to 1))
        expect(DynamoValueAdapter.toMapOrNull(CovForeignValue(prim = 123))).toBeNull()
        expect(DynamoValueAdapter.toMapOrNull(123)).toBeNull()

        expect(DynamoValueAdapter.toCallableOrNull(null)).toBeNull()
        val fn0 = DynamoValueAdapter.toCallableOrNull(CovForeignValue(prim = { "primFn" }))
        expect(fn0!!.call()).toBe("primFn")
        expect(DynamoValueAdapter.toCallableOrNull(CovForeignValue(prim = 123))).toBeNull()
        expect(DynamoValueAdapter.toCallableOrNull(123)).toBeNull()

        // DynamoValueCodec unsigned + foreign fallback paths + boxTyped on all remaining types
        expect(DynamoValueCodec.toLong(1.toUByte())).toBe(1u.toLong())
        expect(DynamoValueCodec.toLong(2.toUShort())).toBe(2u.toLong())
        expect(DynamoValueCodec.toLong(3u)).toBe(3L)
        expect(DynamoValueCodec.toLong(4uL)).toBe(4L)
        expect(DynamoValueCodec.toLong(CovForeignValue(prim = 5L))).toBe(5L)
        expect(DynamoValueCodec.toLong(CovForeignValue(doubleVal = 6.9))).toBe(6L)
        expect(DynamoValueCodec.toLong(CovForeignValue(boolVal = true))).toBe(1L)
        expect(DynamoValueCodec.toLong(CovForeignValue(boolVal = false))).toBe(0L)
        expect(DynamoValueCodec.toLong(CovForeignValue(strVal = "77"))).toBe(77L)
        expect { DynamoValueCodec.toLong(minimalForeign) }.toThrow(DynamoException::class)

        expect(DynamoValueCodec.toDouble(1.toUByte())).toBe(1.0)
        expect(DynamoValueCodec.toDouble(2.toUShort())).toBe(2.0)
        expect(DynamoValueCodec.toDouble(3u)).toBe(3.0)
        expect(DynamoValueCodec.toDouble(4uL)).toBe(4.0)
        expect(DynamoValueCodec.toDouble(CovForeignValue(prim = 5.5))).toBe(5.5)
        expect(DynamoValueCodec.toDouble(CovForeignValue(longVal = 6L))).toBe(6.0)
        expect(DynamoValueCodec.toDouble(CovForeignValue(boolVal = true))).toBe(1.0)
        expect(DynamoValueCodec.toDouble(CovForeignValue(boolVal = false))).toBe(0.0)
        expect(DynamoValueCodec.toDouble(CovForeignValue(strVal = "8.5"))).toBe(8.5)
        expect { DynamoValueCodec.toDouble(minimalForeign) }.toThrow(DynamoException::class)

        expect(DynamoValueCodec.toBool(1.toUByte())).toBe(true)
        expect(DynamoValueCodec.toBool(0.toUByte())).toBe(false)
        expect(DynamoValueCodec.toBool(1.toUShort())).toBe(true)
        expect(DynamoValueCodec.toBool(0.toUShort())).toBe(false)
        expect(DynamoValueCodec.toBool(1u)).toBe(true)
        expect(DynamoValueCodec.toBool(0u)).toBe(false)
        expect(DynamoValueCodec.toBool(1uL)).toBe(true)
        expect(DynamoValueCodec.toBool(0uL)).toBe(false)
        expect(DynamoValueCodec.toBool(CovForeignValue(prim = true))).toBe(true)
        expect(DynamoValueCodec.toBool(CovForeignValue(longVal = 2L))).toBe(true)
        expect(DynamoValueCodec.toBool(CovForeignValue(longVal = 0L))).toBe(false)
        expect(DynamoValueCodec.toBool(CovForeignValue(doubleVal = 1.5))).toBe(true)
        expect(DynamoValueCodec.toBool(CovForeignValue(doubleVal = Double.NaN))).toBe(false)
        expect(DynamoValueCodec.toBool(CovForeignValue(strVal = "ok"))).toBe(true)
        expect(DynamoValueCodec.toBool(CovForeignValue(strVal = ""))).toBe(false)
        expect(DynamoValueCodec.toBool(minimalForeign)).toBe(true)

        expect(DynamoValueCodec.asStringOrNull(CovForeignValue(prim = "x"))).toBe("x")
        expect(DynamoValueCodec.asStringOrNull(selfPrim)).toBeNull()
        expect(DynamoValueCodec.asBooleanOrNull(CovForeignValue(prim = true))).toBe(true)
        expect(DynamoValueCodec.asBooleanOrNull(selfPrim)).toBeNull()
        expect(DynamoValueCodec.toStringValue(CovForeignValue(prim = "p"))).toBe("p")
        expect(DynamoValueCodec.toStringValue(CovForeignValue(longVal = 9L))).toBe("9")
        expect(DynamoValueCodec.toStringValue(CovForeignValue(doubleVal = 2.5))).toBe("2.5")
        expect(DynamoValueCodec.toStringValue(CovForeignValue(boolVal = true))).toBe("true")
        expect(DynamoValueCodec.toStringValue(minimalForeign)).toBe(minimalForeign.toString())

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
            expect(DynamoValueCodec.boxTyped(0L, 0.0, obj, t)).toBe(obj)
        }
    }

    it("exercisesAllDynamoDefaultRuntimeHooksAndStackTraceSupportPaths") {
        val hooks = DynamoDefaultRuntimeHooks.INSTANCE

        // Float/Double binary ops + unsupported
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 2.5, 3L)).toBe(5.5)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_SUB, 2.5f, 3L)).toBe(-0.5)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_MUL, 2.5, 3L)).toBe(7.5)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_DIV, 5.0, 2L)).toBe(2.5)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_MOD, 5.5, 2L)).toBe(1.5)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_POW, 2L, 3L)).toBe(8.0)
        expect {
            hooks.dynamicBinary(DynamoOpcode.DYN_BIT_AND, 1.5, 2.0)
        }.toThrow(UnsupportedOperationException::class)

        // Integer binary ops + unsupported
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 7L, 3L)).toBe(10L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_SUB, 7L, 3L)).toBe(4L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_MUL, 7L, 3L)).toBe(21L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_DIV, 7L, 3L)).toBe(2L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_MOD, 7L, 3L)).toBe(1L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_BIT_AND, 6L, 3L)).toBe(2L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_BIT_OR, 4L, 3L)).toBe(7L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_BIT_XOR, 6L, 3L)).toBe(5L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_SHL, 2L, 3L)).toBe(16L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_SHR, 16L, 3L)).toBe(2L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_USHR, -16L, 2L)).toBe((-16L ushr 2))
        expect {
            hooks.dynamicBinary(DynamoOpcode.NOP, 1L, 2L)
        }.toThrow(UnsupportedOperationException::class)

        // Compare ops + unsupported
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_EQ, 5L, 5L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_EQ, "a", "a")).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_NE, 5L, 6L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_NE, 5L, 6L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, 1L, 2L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LE, 2L, 2L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, 3L, 2L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GE, 3L, 3L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 1L, 2L)).toBe(-1)
        expect {
            hooks.dynamicCompare(DynamoOpcode.NOP, 1L, 2L)
        }.toThrow(UnsupportedOperationException::class)

        // Unary ops + unsupported
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 2.5)).toBe(-2.5)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 1.5f)).toBe(-1.5)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 5L)).toBe(-5L)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_POS, 2.5)).toBe(2.5)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_POS, 1.5f)).toBe(1.5)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_POS, 5L)).toBe(5L)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_BIT_NOT, 5L)).toBe(5L.inv())
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_NOT, 0L)).toBe(true)
        expect {
            hooks.dynamicUnary(DynamoOpcode.NOP, 1L)
        }.toThrow(UnsupportedOperationException::class)

        expect(hooks.dynamicConcat("a", "b")).toBe("ab")
        expect(hooks.isTruthy("yes")).toBe(true)
        expect(hooks.typeOf(null)).toBe("null")
        expect(hooks.typeOf(true)).toBe("boolean")
        expect(hooks.typeOf(1.5f)).toBe("number")
        expect(hooks.typeOf(CovNamedFoo())).toBe("object")
        expect(hooks.instanceOf(CovNamedFoo(), null, "CovNamedFoo")).toBe(true)
        expect(hooks.instanceOf(CovNamedFoo(), null, "pkg.CovNamedFoo")).toBe(true)
        expect(hooks.instanceOf(CovNamedFoo(), "CovNamedFoo", null)).toBe(true)
        expect(hooks.instanceOf(null, null, "CovNamedFoo")).toBe(false)
        expect(hooks.instanceOf(CovNamedFoo(), 123, "Other")).toBe(false)
        expect(hooks.cast("42", DynamoType.I64)).toBe(42L)

        // Properties on shape (present + missing slot fallback), Map, plain object, null
        val shape = SpiTestShape(1, mapOf("slotProp" to 0), arrayOf("slotVal"))
        expect(hooks.getProperty(shape, "slotProp")).toBe("slotVal")
        hooks.setProperty(shape, "slotProp", "updated")
        expect(hooks.getProperty(shape, "slotProp")).toBe("updated")
        hooks.setProperty(shape, "extra", 99)
        expect(hooks.getProperty(shape, "extra")).toBe(99)
        expect(hooks.getProperty(null, "x")).toBeNull()
        hooks.setProperty(null, "x", 1)
        expect(hooks.deleteProperty(null, "x")).toBe(false)

        val mapObj = hooks.newObject(null) as MutableMap<*, *>
        hooks.setProperty(mapObj, "k", "v")
        expect(hooks.getProperty(mapObj, "k")).toBe("v")
        expect(hooks.deleteProperty(mapObj, "k")).toBe(true)

        // Indices on MutableList, Array, ByteArray, IntArray, LongArray, DoubleArray, Map, plain object, null
        expect(hooks.getIndex(null, 0)).toBeNull()
        hooks.setIndex(null, 0, 1)
        expect(hooks.deleteIndex(null, 0)).toBe(false)

        @Suppress("UNCHECKED_CAST")
        val list = hooks.newArray(arrayOf("a", "b")) as MutableList<Any?>
        hooks.setIndex(list, 1, "z")
        expect(hooks.getIndex(list, 1)).toBe("z")
        expect(hooks.deleteIndex(list, 1)).toBe(true)
        expect(list[1]).toBeNull()
        expect(hooks.deleteIndex(list, 99)).toBe(false)

        val arr = arrayOf<Any?>(1, 2)
        hooks.setIndex(arr, 0, 10)
        expect(hooks.getIndex(arr, 0)).toBe(10)
        val bytes = byteArrayOf(1, 2)
        hooks.setIndex(bytes, 0, 9L)
        expect(hooks.getIndex(bytes, 0)).toBe(9.toByte())
        val ints = intArrayOf(1, 2)
        hooks.setIndex(ints, 0, 8L)
        expect(hooks.getIndex(ints, 0)).toBe(8)
        val longs = longArrayOf(1L, 2L)
        hooks.setIndex(longs, 0, 7)
        expect(hooks.getIndex(longs, 0)).toBe(7L)
        val doubles = doubleArrayOf(1.0, 2.0)
        hooks.setIndex(doubles, 0, 6.5)
        expect(hooks.getIndex(doubles, 0)).toBe(6.5)
        val idxMap = linkedMapOf<Any?, Any?>("a" to 1)
        hooks.setIndex(idxMap, "b", 2)
        expect(hooks.getIndex(idxMap, "b")).toBe(2)
        expect(hooks.deleteIndex(idxMap, "b")).toBe(true)

        // Calls, closures, cells, exceptions, await
        expect { hooks.callDirect("missing", emptyArray()) }.toThrow(UnsupportedOperationException::class)
        expect { hooks.callMethod(Any(), "missing", emptyArray()) }.toThrow(UnsupportedOperationException::class)
        expect { hooks.callDynamic("not-callable", null, emptyArray()) }.toThrow(UnsupportedOperationException::class)
        expect { hooks.construct("not-callable", emptyArray()) }.toThrow(UnsupportedOperationException::class)
        expect { hooks.newInstance("MissingCls", emptyArray()) }.toThrow(UnsupportedOperationException::class)

        val fnDecl = DynamoFunctionDecl("c", "c", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        val closure = hooks.createClosure(fnDecl, emptyArray()) { a -> a.size }
        @Suppress("UNCHECKED_CAST")
        expect((closure as (Array<Any?>) -> Any?).invoke(arrayOf(1, 2))).toBe(2)
        expect(hooks.construct(closure, arrayOf("x"))).toBe(1)
        val targetWithMethod = mutableMapOf<String, Any?>("fn" to closure)
        expect(hooks.callMethod(targetWithMethod, "fn", arrayOf(1, 2))).toBe(2)

        val arrCell = arrayOf<Any?>("v1")
        expect(hooks.loadCell(arrCell)).toBe("v1")
        hooks.storeCell(arrCell, "v2")
        expect(hooks.loadCell(arrCell)).toBe("v2")
        expect(hooks.loadCell("raw")).toBe("raw")

        val wrappedPayload = hooks.wrapException(DynamoException("pay"))
        expect(wrappedPayload).toBe("pay")
        val plainErr = IllegalStateException("plain")
        expect(hooks.wrapException(plainErr)).toBe(plainErr)
        expect(hooks.toThrowable(plainErr)).toBe(plainErr)
        expect(hooks.toThrowable("str") is DynamoException).toBe(true)
        expect(hooks.matchesExceptionType(CovNamedFoo(), null)).toBe(true)
        expect(hooks.matchesExceptionType(null, "CovNamedFoo")).toBe(false)
        expect(hooks.matchesExceptionType(CovNamedFoo(), "CovNamedFoo")).toBe(true)
        expect(hooks.matchesExceptionType(CovNamedFoo(), "pkg.CovNamedFoo")).toBe(true)
        expect(hooks.awaitValue("val")).toBe("val")

        // StackTraceSupport capacity growth, default line, clear, format, and DynamoException.withStackTrace
        val trace = DynamoStackTraceSupport(initialCapacity = 8)
        for (i in 0 until 12) {
            trace.pushFrame(null, "f$i")
        }
        expect(trace.depth()).toBe(12)
        val snap = trace.snapshot()
        expect(snap[0].toString()).toBe("f11 (<unknown>)")
        expect(snap[11].format()).toBe("f0 (<unknown>)")
        trace.clear()
        expect(trace.depth()).toBe(0)

        val lineNoClass = DynamoStackTraceLine(functionName = "top", sourceFile = "a.js", line = 5)
        expect(lineNoClass.toString()).toBe("top (a.js:5)")
        val lineInstance = DynamoStackTraceLine(
            functionName = "m",
            className = "C",
            namespace = "ns",
            sourceFile = "C.php",
            line = 9,
            isStatic = false
        )
        expect(lineInstance.toString()).toBe("ns.C->m (C.php:9)")

        val ex = DynamoException("e")
        expect(ex.withStackTrace(emptyList())).toBe(ex)
        val exWithTrace = ex.withStackTrace(snap)
        expect(exWithTrace.withStackTrace(snap)).toBe(exWithTrace)

        // ExecutionStats and default CompiledFunction/Module params
        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
        stats.recordInvocation(DynamoExecutionTier.JVM_BYTECODE)
        stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
        expect(stats.totalInvocations()).toBe(3L)
        stats.reset()
        expect(stats.totalInvocations()).toBe(0L)

        val cf = CovCompiledFn(fnDecl)
        expect(cf.invoke()).toBe(0)
        val cm = CovCompiledMod(DynamoModule("m"))
        expect(cm.invokeFunction("x")).toBe(0)
    }
}
