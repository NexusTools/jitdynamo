package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class Near100ForeignValue(
    override val foreignLanguageTag: String = "near100",
    override val foreignKind: Int = DynamoForeignValue.FOREIGN_KIND_UNKNOWN,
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

private class Near100Shape(
    override val dynamoShapeId: Int,
    private val slotMap: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = slots[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        slots[slot] = value
    }
    override fun resolveDynamoSlot(name: String): Int = slotMap[name] ?: -1
}

private class Near100NamedTarget

private class Near100SelfPrimForeign : DynamoForeignValue {
    override val foreignLanguageTag: String = "self"
    override fun unwrapPrimitiveOrNull(): Any? = this
    override fun asForeignBool(): Boolean? = null
    override fun asForeignLong(): Long? = null
    override fun asForeignDouble(): Double? = null
    override fun asForeignString(): String? = null
}

private class Near100ChainedForeign(
    private val next: Any?
) : DynamoForeignValue {
    override val foreignLanguageTag: String = "chain"
    override fun unwrapPrimitiveOrNull(): Any? = next
    override fun asForeignBool(): Boolean? = null
    override fun asForeignLong(): Long? = null
    override fun asForeignDouble(): Double? = null
    override fun asForeignString(): String? = null
}

@JestSuite
val runtimeSpiNear100CoverageTestSuite = jestSuite("RuntimeSpiNear100CoverageTest") {
    it("exercisesExecutionStatsSettersGettersAndJavacTier") {
        val stats = DynamoExecutionStats()
        stats.interpreterInvocations = 3L
        stats.jvmInvocations = 4L
        stats.nativeInvocations = 5L
        stats.loopBackEdges = 6L
        stats.tierPromotions = 7L
        stats.icHits = 8L
        stats.icMisses = 9L
        stats.exceptionsThrown = 10L
        stats.recordPromotionFailure()
        stats.recordInvocation(DynamoExecutionTier.JVM_JAVAC)
        stats.recordLoopBackEdge()
        stats.recordTierPromotion()
        stats.recordIcHit()
        stats.recordIcMiss()
        stats.recordExceptionThrown()

        expect(stats.interpreterInvocations).toBe(3L)
        expect(stats.jvmInvocations).toBe(5L)
        expect(stats.nativeInvocations).toBe(5L)
        expect(stats.loopBackEdges).toBe(7L)
        expect(stats.tierPromotions).toBe(8L)
        expect(stats.icHits).toBe(9L)
        expect(stats.icMisses).toBe(10L)
        expect(stats.exceptionsThrown).toBe(11L)
        expect(stats.promotionFailures).toBe(1L)
        expect(stats.totalInvocations()).toBe(13L)
        expect(stats.toString().contains("promotionFailures=1")).toBe(true)

        stats.reset()
        expect(stats.tierPromotions).toBe(0L)
        expect(stats.promotionFailures).toBe(0L)
    }

    it("exercisesForeignValueAndValueAdapterAllKindsAndFallbacks") {
        val rawNull = Near100ForeignValue()
        expect(rawNull.asForeignLongRaw()).toBe(0L)
        expect(rawNull.asForeignDoubleRaw().isNaN()).toBe(true)
        val rawSet = Near100ForeignValue(longVal = 77L, doubleVal = 2.5)
        expect(rawSet.asForeignLongRaw()).toBe(77L)
        expect(rawSet.asForeignDoubleRaw()).toBe(2.5)

        val bytes = byteArrayOf(1, 2)
        val list = listOf("x", 1)
        val map = mapOf("k" to "v")
        val shape = Near100Shape(1, mapOf("a" to 0), arrayOf(10))
        val callable = object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any? = args.size
            override fun callArray(receiver: Any?, args: Array<Any?>): Any? = args.size
        }

        // Typed foreignKind branches (both populated and null fallback)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_NULL))).toBeNull()
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_BOOL, boolVal = true))).toBe(true)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_BOOL, longVal = 1L))).toBe(1L)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_LONG, longVal = 99L))).toBe(99L)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_DOUBLE, doubleVal = 1.25))).toBe(1.25)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_STRING, strVal = "hi"))).toBe("hi")
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_STRING, boolVal = false))).toBe(false)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_BYTES, bytesVal = bytes))).toBe(bytes)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_BYTES, strVal = "b"))).toBe("b")
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_LIST, listVal = list))).toEqual(list)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_LIST, strVal = "l"))).toBe("l")
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_MAP, mapVal = map))).toEqual(map)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_MAP, strVal = "m"))).toBe("m")
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_SHAPE, shapeVal = shape))).toBe(shape)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_SHAPE, strVal = "s"))).toBe("s")
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_CALLABLE, callableVal = callable))).toBe(callable)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_CALLABLE, strVal = "c"))).toBe("c")
        val opaque = Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_OPAQUE, strVal = "ignored")
        expect(DynamoValueAdapter.toHostValue(opaque)).toBe(opaque)

        // Legacy unwrap fallback branches
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(listVal = list))).toEqual(list)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(mapVal = map))).toEqual(map)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(callableVal = callable))).toBe(callable)
        expect(DynamoValueAdapter.toHostValue(Near100ForeignValue(longVal = Long.MAX_VALUE, doubleVal = 1.5))).toBe(1.5)

        // Self-primitive guards in toListOrNull / toMapOrNull / toCallableOrNull
        val selfPrim = Near100SelfPrimForeign()
        expect(DynamoValueAdapter.toListOrNull(selfPrim)).toBeNull()
        expect(DynamoValueAdapter.toMapOrNull(selfPrim)).toBeNull()
        expect(DynamoValueAdapter.toCallableOrNull(selfPrim)).toBeNull()

        // callArray on Function0 and Function1 adapters
        val fn0 = DynamoValueAdapter.toCallableOrNull({ "zero" })!!
        expect(fn0.callArray(null, emptyArray())).toBe("zero")
        val fn1 = DynamoValueAdapter.toCallableOrNull { args: Array<Any?> -> args.size + 10 }!!
        expect(fn1.call(null, "a", "b")).toBe(12)
        expect(fn1.callArray(null, arrayOf("a"))).toBe(11)
    }

    it("exercisesDefaultRuntimeHooksReadOnlyComparisonsAndCallTargets") {
        val hooks = DynamoDefaultRuntimeHooks()
        val ro = DynamoDefaultRuntimeHooks.INSTANCE

        // Read-only INSTANCE guards
        val plain = Near100NamedTarget()
        val shapeMissingSlot = Near100Shape(7, mapOf("a" to 0), arrayOf(1))
        expect { ro.setProperty(plain, "p", 1) }.toThrow(DynamoException::class)
        expect { ro.setProperty(shapeMissingSlot, "missing", 1) }.toThrow(DynamoException::class)
        expect { ro.deleteProperty(plain, "p") }.toThrow(DynamoException::class)
        expect { ro.setIndex(plain, "i", 1) }.toThrow(DynamoException::class)
        expect { ro.deleteIndex(plain, "i") }.toThrow(DynamoException::class)
        expect { ro.setStatic("Cls.prop", 1) }.toThrow(DynamoException::class)
        expect { ro.storeEnv("e", 1) }.toThrow(DynamoException::class)
        expect { ro.defineEnv("e", 1) }.toThrow(DynamoException::class)

        val artDesc = DynamoPrecompiledArtifactDescriptor("art1", "id", mapOf("k" to "v"))
        val roArt = ro.resolvePrecompiledArtifact(artDesc)
        expect(roArt is Map<*, *>).toBe(true)

        // Integral & NaN & Long-vs-Double boundary comparisons
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_EQ, 5.toByte(), 5.toUInt())).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_NE, 5.toShort(), 6.toUShort())).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_EQ, 5.toUByte(), 5L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_STRICT_NE, "a", "a")).toBe(false)

        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, Double.NaN, 1.0)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, 1.0, Float.NaN)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LE, Double.NaN, 1.0)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LE, 1.0, Float.NaN)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, Double.NaN, 1.0)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, 1.0, Float.NaN)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GE, Double.NaN, 1.0)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GE, 1.0, Float.NaN)).toBe(false)

        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 5L, Double.NaN)).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, Double.NaN, 5L)).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, Long.MIN_VALUE, Long.MIN_VALUE.toDouble())).toBe(0)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 0L, Long.MIN_VALUE.toDouble())).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 0L, -1e30)).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, Long.MAX_VALUE, 1e20)).toBe(-1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 5L, 5.5)).toBe(-1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, -5L, -5.5)).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 5.5, 5L)).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 5.0, 5L)).toBe(0)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 5.0f, 6.0)).toBe(-1)

        // typeOf, instanceOf, property & index expando/deletion
        expect(hooks.typeOf(1.toByte())).toBe("number")
        expect(hooks.typeOf(1.toShort())).toBe("number")
        expect(hooks.typeOf(1)).toBe("number")
        expect(hooks.typeOf(1L)).toBe("number")
        expect(hooks.typeOf(1.0)).toBe("number")
        expect(hooks.typeOf { 1 }).toBe("function")
        expect(hooks.instanceOf(Near100NamedTarget(), "pkg.Near100NamedTarget", null)).toBe(true)

        expect(hooks.getProperty(shapeMissingSlot, "missing")).toBeNull()
        expect(hooks.getProperty(plain, "missing")).toBeNull()
        hooks.setProperty(plain, "dyn", 42)
        expect(hooks.getProperty(plain, "dyn")).toBe(42)
        expect(hooks.deleteProperty(plain, "dyn")).toBe(true)
        expect(hooks.deleteProperty(plain, "dyn")).toBe(false)

        val mmap = mutableMapOf<String, Any?>("a" to 1)
        expect(hooks.deleteProperty(mmap, "missing")).toBe(false)

        expect(hooks.getIndex(plain, "idx")).toBeNull()
        hooks.setIndex(plain, "idx", 99)
        expect(hooks.getIndex(plain, "idx")).toBe(99)
        expect(hooks.deleteIndex(plain, "idx")).toBe(true)
        expect(hooks.deleteIndex(plain, "idx")).toBe(false)
        expect(hooks.deleteIndex(mmap, "missing")).toBe(false)

        // DefaultClosure.call(vararg), Function0, ForeignCallable, ChainedForeign, depth limit
        val fnDecl = DynamoFunctionDecl("c", "c", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        val closure = hooks.createClosure(fnDecl, emptyArray()) { args -> args.size } as DynamoCallable
        expect(closure.call(null, "a", "b")).toBe(2)

        expect(hooks.callDynamic({ "ok0" }, null, emptyArray())).toBe("ok0")
        val fc = Near100ForeignValue(callableVal = closure)
        expect(hooks.callDynamic(fc, null, arrayOf("x"))).toBe(1)
        val chained = Near100ChainedForeign(Near100ChainedForeign(closure))
        expect(hooks.callDynamic(chained, null, arrayOf("x", "y", "z"))).toBe(3)
        expect { hooks.callDynamic(Near100SelfPrimForeign(), null, emptyArray()) }.toThrow(DynamoException::class)

        var deepChain: Any = Near100SelfPrimForeign()
        for (i in 0 until 10) {
            deepChain = Near100ChainedForeign(deepChain)
        }
        expect { hooks.callDynamic(deepChain, null, emptyArray()) }.toThrow(DynamoException::class)

        // storeCell on empty array and non-cell
        val emptyArr = emptyArray<Any?>()
        hooks.storeCell(emptyArr, "ignored")
        expect(hooks.loadCell(emptyArr)).toBeNull()
        hooks.storeCell("not-a-cell", "ignored")

        // resolvePrecompiledArtifact variants + caching
        val binDesc = DynamoPrecompiledArtifactDescriptor("bin", "id", binaryPayload = byteArrayOf(7, 8))
        val emptyDesc = DynamoPrecompiledArtifactDescriptor("empty", "id")
        val cachedMap = hooks.resolvePrecompiledArtifact(artDesc)
        expect(hooks.resolvePrecompiledArtifact(artDesc)).toBe(cachedMap)
        val resolvedBin = hooks.resolvePrecompiledArtifact(binDesc) as ByteArray
        expect(resolvedBin.size).toBe(2)
        expect(hooks.resolvePrecompiledArtifact(emptyDesc)).toBe(emptyDesc)
    }

    it("exercisesPolymorphicIcRecordShapeUpdatesAndMegamorphicSetProperty") {
        val hooks = DynamoDefaultRuntimeHooks()
        val ic = DynamoPolymorphicIC("prop")
        ic.hitCount = 4L
        ic.missCount = 2L
        expect(ic.hitCount).toBe(4L)
        expect(ic.missCount).toBe(2L)
        ic.recordHit()
        ic.recordMiss()
        expect(ic.hitCount).toBe(5L)
        expect(ic.missCount).toBe(3L)

        // Negative slot ignored
        ic.recordShape(1, -1)
        expect(ic.entryCount).toBe(0)
        expect(ic.lookupSlot(1)).toBe(-1)

        // Record & update slot for existing shape
        ic.recordShape(10, 0)
        expect(ic.lookupSlot(10)).toBe(0)
        ic.recordShape(10, 0) // identical slot early return
        ic.recordShape(10, 2) // updated slot
        expect(ic.lookupSlot(10)).toBe(2)
        expect(ic.snapshotEntries()).toEqual(listOf(10 to 2))

        // Fill up to 4 entries and go megamorphic via recordShape
        ic.recordShape(20, 0)
        ic.recordShape(30, 0)
        ic.recordShape(40, 0)
        ic.recordShape(50, 0)
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(ic.lookupSlot(10)).toBe(-1)
        ic.recordShape(60, 0) // early return in MEGAMORPHIC

        // setProperty & getProperty on non-shape, missing slot on shape, and transition via setProperty
        val ic2 = DynamoPolymorphicIC("f")
        val sMissing = Near100Shape(1, emptyMap(), emptyArray())
        ic2.setProperty(sMissing, 11, hooks)
        expect(ic2.getProperty(sMissing, hooks)).toBe(11)

        val plain = Near100NamedTarget()
        ic2.setProperty(plain, 22, hooks)
        expect(ic2.getProperty(plain, hooks)).toBe(22)

        for (id in 1..4) {
            val s = Near100Shape(id, mapOf("f" to 0), arrayOf(0))
            ic2.setProperty(s, id * 10, hooks)
            expect(ic2.getProperty(s, hooks)).toBe(id * 10)
        }
        val s5 = Near100Shape(5, mapOf("f" to 0), arrayOf(0))
        ic2.setProperty(s5, 50, hooks)
        expect(ic2.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        ic2.setProperty(s5, 55, hooks)
        expect(ic2.getProperty(s5, hooks)).toBe(55)
    }

    it("exercisesDynamoRuntimeHooksDefaultMethodsAndMatchesGuardType") {
        val hooks = DynamoDefaultRuntimeHooks()
        hooks.onLoopBackEdge()
        hooks.onCallEnter(1)
        val regexDesc = DynamoRegexDescriptor("pat", "^a$", dialect = DynamoRegexDialect.ECMASCRIPT)
        expect(hooks.resolvePrecompiledRegex(regexDesc)).toBe(regexDesc)
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "hi", listOf("hi"))
        expect(hooks.resolveFormatTemplate(fmtDesc)).toBe(fmtDesc)

        val fStr = Near100ForeignValue(strVal = "fstr")
        val fNum = Near100ForeignValue(longVal = 7L)
        expect(hooks.concatStrings(arrayOf("a", null, fStr, fNum, 9))).toBe("afstr79")

        // matchesGuardType across all DynamoType subclasses
        expect(hooks.matchesGuardType(null, DynamoType.Void)).toBe(true)
        expect(hooks.matchesGuardType(Unit, DynamoType.Void)).toBe(true)
        expect(hooks.matchesGuardType(1, DynamoType.Void)).toBe(false)
        expect(hooks.matchesGuardType("anything", DynamoType.Dynamic)).toBe(true)
        expect(hooks.matchesGuardType(true, DynamoType.Bool)).toBe(true)
        expect(hooks.matchesGuardType(1, DynamoType.Bool)).toBe(false)
        expect(hooks.matchesGuardType(1.toByte(), DynamoType.I8)).toBe(true)
        if (DynamoPlatformNumbers.hasDistinctNumericBoxing) {
            expect(hooks.matchesGuardType(1, DynamoType.I8)).toBe(false)
        }
        expect(hooks.matchesGuardType(200, DynamoType.I8)).toBe(false)
        expect(hooks.matchesGuardType(1.5, DynamoType.I8)).toBe(false)
        expect(hooks.matchesGuardType(200.toUByte(), DynamoType.U8)).toBe(true)
        expect(hooks.matchesGuardType(255, DynamoType.U8)).toBe(true)
        expect(hooks.matchesGuardType(256, DynamoType.U8)).toBe(false)
        expect(hooks.matchesGuardType((-1).toByte(), DynamoType.U8)).toBe(false)
        expect(hooks.matchesGuardType(5.toByte(), DynamoType.U8)).toBe(true)
        expect(hooks.matchesGuardType(1.toShort(), DynamoType.I16)).toBe(true)
        expect(hooks.matchesGuardType(1.toByte(), DynamoType.I16)).toBe(true)
        expect(hooks.matchesGuardType(1L, DynamoType.I16)).toBe(false)
        expect(hooks.matchesGuardType(1, DynamoType.I32)).toBe(true)
        expect(hooks.matchesGuardType(1.toShort(), DynamoType.I32)).toBe(true)
        expect(hooks.matchesGuardType(1.toByte(), DynamoType.I32)).toBe(true)
        expect(hooks.matchesGuardType(1L, DynamoType.I32)).toBe(false)
        expect(hooks.matchesGuardType(1L, DynamoType.I64)).toBe(true)
        expect(hooks.matchesGuardType(1, DynamoType.I64)).toBe(true)
        expect(hooks.matchesGuardType(1.toShort(), DynamoType.I64)).toBe(true)
        expect(hooks.matchesGuardType(1.toByte(), DynamoType.I64)).toBe(true)
        expect(hooks.matchesGuardType("no", DynamoType.I64)).toBe(false)
        expect(hooks.matchesGuardType(1.5f, DynamoType.F32)).toBe(true)
        if (DynamoPlatformNumbers.hasDistinctNumericBoxing) {
            expect(hooks.matchesGuardType(1.5, DynamoType.F32)).toBe(false)
        }
        expect(hooks.matchesGuardType(1.1, DynamoType.F32)).toBe(false)
        expect(hooks.matchesGuardType(1.5, DynamoType.F64)).toBe(true)
        expect(hooks.matchesGuardType(1.5f, DynamoType.F64)).toBe(true)
        expect(hooks.matchesGuardType("no", DynamoType.F64)).toBe(false)
        expect(hooks.matchesGuardType(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_STRING, strVal = "s"), DynamoType.Str)).toBe(true)
        expect(hooks.matchesGuardType(null, DynamoType.Nullable(DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType(5, DynamoType.Nullable(DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType("x", DynamoType.Nullable(DynamoType.I32))).toBe(false)
        expect(hooks.matchesGuardType("x", DynamoType.ByRef(DynamoType.Str))).toBe(true)
        expect(hooks.matchesGuardType(null, DynamoType.ByRef(DynamoType.Str))).toBe(false)

        val arrTy = DynamoType.ArrayOf(DynamoType.Dynamic)
        expect(hooks.matchesGuardType(listOf(1), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(arrayOf(1), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(byteArrayOf(1), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(shortArrayOf(1), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(intArrayOf(1), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(longArrayOf(1), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(floatArrayOf(1f), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(doubleArrayOf(1.0), arrTy)).toBe(true)
        expect(hooks.matchesGuardType(booleanArrayOf(true), arrTy)).toBe(true)
        expect(hooks.matchesGuardType("notArr", arrTy)).toBe(false)

        expect(hooks.matchesGuardType(mapOf("a" to 1), DynamoType.MapOf(DynamoType.Str, DynamoType.I32))).toBe(true)
        expect(hooks.matchesGuardType("no", DynamoType.MapOf(DynamoType.Str, DynamoType.I32))).toBe(false)

        val tupleTy = DynamoType.Tuple(listOf(DynamoType.Str, DynamoType.I32))
        expect(hooks.matchesGuardType(listOf("a", 1), tupleTy)).toBe(true)
        expect(hooks.matchesGuardType(listOf("a"), tupleTy)).toBe(false)
        expect(hooks.matchesGuardType(listOf("a", "bad"), tupleTy)).toBe(false)
        expect(hooks.matchesGuardType("notTuple", tupleTy)).toBe(false)

        val unionTy = DynamoType.Union(listOf(DynamoType.Str, DynamoType.Bool))
        expect(hooks.matchesGuardType(true, unionTy)).toBe(true)
        expect(hooks.matchesGuardType(123, unionTy)).toBe(false)

        val fnTy = DynamoType.FunctionType(emptyList(), DynamoType.Void)
        expect(hooks.matchesGuardType({ 1 }, fnTy)).toBe(true)
        expect(hooks.matchesGuardType(Near100ForeignValue(foreignKind = DynamoForeignValue.FOREIGN_KIND_CALLABLE, callableVal = DynamoValueAdapter.toCallableOrNull { 1 }), fnTy)).toBe(true)
        expect(hooks.matchesGuardType(123, fnTy)).toBe(false)

        val targetObj = Near100NamedTarget()
        expect(hooks.matchesGuardType(null, DynamoType.Ref("Near100NamedTarget"))).toBe(false)
        expect(hooks.matchesGuardType(targetObj, DynamoType.Ref("Near100NamedTarget"))).toBe(true)
        expect(hooks.matchesGuardType(targetObj, DynamoType.Ref("pkg.Near100NamedTarget"))).toBe(true)
        expect(hooks.matchesGuardType(targetObj, DynamoType.Ref("Other"))).toBe(false)

        expect(hooks.matchesGuardType(null, DynamoType.GenericRef("Near100NamedTarget", listOf(DynamoType.I32)))).toBe(false)
        expect(hooks.matchesGuardType(targetObj, DynamoType.GenericRef("pkg.Near100NamedTarget", listOf(DynamoType.I32)))).toBe(true)
        expect(hooks.matchesGuardType(targetObj, DynamoType.GenericRef("Other", listOf(DynamoType.I32)))).toBe(false)

        expect(hooks.matchesGuardType(123, DynamoType.TypeVar("T"))).toBe(true)
        expect(hooks.matchesGuardType("ok", DynamoType.TypeVar("T", listOf(DynamoType.Str)))).toBe(true)
        expect(hooks.matchesGuardType(123, DynamoType.TypeVar("T", listOf(DynamoType.Str)))).toBe(false)
    }

    it("exercisesStackTraceSupportPopUpdateLineAndExceptionCopy") {
        val trace = DynamoStackTraceSupport()
        trace.popFrame() // empty no-op
        trace.updateTopLine(10) // empty no-op
        expect(trace.snapshot()).toEqual(emptyList<DynamoStackTraceLine>())

        val descWithEmptyName = DynamoStackFrameDescriptor(
            canonicalId = "id1",
            originalFunctionName = "",
            originalClassName = "MyCls",
            originalNamespace = "",
            sourceFile = "foo.kt",
            isStatic = true
        )
        trace.pushFrame(descWithEmptyName, "fallbackFn", line = 5)
        trace.updateTopLine(-1) // ignored negative line
        trace.updateTopLine(12)
        val snap = trace.snapshot()
        expect(snap.size).toBe(1)
        expect(snap[0].format()).toBe("MyCls::fallbackFn (foo.kt:12)")

        trace.popFrame()
        expect(trace.depth()).toBe(0)

        val ex = DynamoException(null)
        val exWithTrace = ex.withStackTrace(snap)
        expect(exWithTrace.stackTraceLines).toEqual(snap)
        expect(exWithTrace.message).toBe("Dynamo runtime exception")
    }
}
