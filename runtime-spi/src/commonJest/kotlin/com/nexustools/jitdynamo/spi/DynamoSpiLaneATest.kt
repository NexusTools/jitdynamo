package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class FastKindForeignValue(
    override val foreignKind: Int,
    private val longRaw: Long = 0L,
    private val doubleRaw: Double = Double.NaN,
    private val strVal: String? = null
) : DynamoForeignValue {
    var boxedLongCalls = 0
    var boxedDoubleCalls = 0
    override val foreignLanguageTag: String = "fast-test"
    override fun unwrapPrimitiveOrNull(): Any? = null
    override fun asForeignBool(): Boolean? = null
    override fun asForeignLong(): Long? {
        boxedLongCalls++
        return longRaw
    }
    override fun asForeignLongRaw(): Long = longRaw
    override fun asForeignDouble(): Double? {
        boxedDoubleCalls++
        return doubleRaw
    }
    override fun asForeignDoubleRaw(): Double = doubleRaw
    override fun asForeignString(): String? = strVal
}

@JestSuite
val dynamoSpiLaneATestSuite = jestSuite("DynamoSpiLaneATest") {
    it("compares64BitLongsAbove2Pow53WithoutPrecisionLoss") {
        val hooks = DynamoDefaultRuntimeHooks()
        val a = 9007199254740992L // 2^53
        val b = 9007199254740993L // 2^53 + 1 (rounds to 2^53 in IEEE-754 Double!)

        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, a, b)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, b, a)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LE, b, a)).toBe(false)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, b, a)).toBe(1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, Long.MAX_VALUE - 1L, Long.MAX_VALUE)).toBe(-1)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_GT, b, 9007199254740992.0)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, 9007199254740992.0, b)).toBe(true)
    }

    it("storesObjectExpandosByIdentityEvenOnEqualMutableListsAndMutations") {
        val hooks = DynamoDefaultRuntimeHooks()
        val listA = mutableListOf(1, 2)
        val listB = mutableListOf(1, 2)
        val setA = mutableSetOf(1, 2)
        val setB = mutableSetOf(1, 2)

        hooks.setProperty(listA, "tag", "alpha")
        hooks.setIndex(setA, "meta", 101)
        expect(hooks.getProperty(listA, "tag")).toBe("alpha")
        expect(hooks.getProperty(listB, "tag")).toBeNull()
        expect(hooks.getIndex(setA, "meta")).toBe(101)
        expect(hooks.getIndex(setB, "meta")).toBeNull()

        // Mutating listA/setA changes structural hashCode/equals, yet identity-keyed lookup must still work.
        listA.add(3)
        setA.add(3)
        expect(hooks.getProperty(listA, "tag")).toBe("alpha")
        expect(hooks.getIndex(setA, "meta")).toBe(101)
        expect(hooks.deleteProperty(listA, "tag")).toBe(true)
        expect(hooks.getProperty(listA, "tag")).toBeNull()
        expect(hooks.deleteIndex(setA, "meta")).toBe(true)
        expect(hooks.getIndex(setA, "meta")).toBeNull()
    }

    it("enforcesStatelessReadOnlySharedDefaultHooksInstance") {
        val shared = DynamoDefaultRuntimeHooks.INSTANCE
        expect { shared.setStatic("Foo.x", 1) }.toThrow(DynamoException::class)
        expect { shared.storeEnv("v", 2) }.toThrow(DynamoException::class)
        expect { shared.defineEnv("v", 2) }.toThrow(DynamoException::class)
        expect { shared.setProperty(Any(), "prop", 3) }.toThrow(DynamoException::class)
        expect { shared.setIndex(Any(), "key", 4) }.toThrow(DynamoException::class)
        expect { shared.deleteProperty(Any(), "prop") }.toThrow(DynamoException::class)
        expect { shared.deleteIndex(Any(), "key") }.toThrow(DynamoException::class)

        expect(shared.getStatic("Foo.x")).toBeNull()
        expect(shared.loadEnv("v")).toBeNull()
    }

    it("fastPathsForeignKindAndDirectCallArrayAndTracksPromotionFailures") {
        val fLong = FastKindForeignValue(DynamoForeignValue.FOREIGN_KIND_LONG, longRaw = 9876543210123L)
        val fDouble = FastKindForeignValue(DynamoForeignValue.FOREIGN_KIND_DOUBLE, doubleRaw = 12.25)
        val fNull = FastKindForeignValue(DynamoForeignValue.FOREIGN_KIND_NULL)
        val fOpaque = FastKindForeignValue(DynamoForeignValue.FOREIGN_KIND_OPAQUE)

        expect(DynamoValueAdapter.toHostValue(fLong)).toBe(9876543210123L)
        expect(fLong.boxedLongCalls).toBe(0)
        expect(DynamoValueAdapter.toHostValue(fDouble)).toBe(12.25)
        expect(fDouble.boxedDoubleCalls).toBe(0)
        expect(DynamoValueAdapter.toHostValue(fNull)).toBeNull()
        expect(DynamoValueAdapter.toHostValue(fOpaque)).toBe(fOpaque)

        var usedCallArray = false
        val callable = object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any? = "vararg:${args.size}"
            override fun callArray(receiver: Any?, args: Array<Any?>): Any? {
                usedCallArray = true
                return "${receiver ?: "null"}:${args.joinToString(",")}"
            }
        }
        val hooks = DynamoDefaultRuntimeHooks()
        expect(hooks.callDynamic(callable, "recv", arrayOf(1, 2))).toBe("recv:1,2")
        expect(usedCallArray).toBe(true)

        val stats = DynamoExecutionStats()
        stats.recordPromotionFailure()
        stats.recordPromotionFailure()
        expect(stats.promotionFailures).toBe(2L)
        expect(stats.toString().contains("promotionFailures=2")).toBe(true)
        stats.reset()
        expect(stats.promotionFailures).toBe(0L)

        var failedFn = ""
        val policy = DynamoTieringPolicy(onPromotionFailure = { name, _ -> failedFn = name })
        policy.onPromotionFailure?.invoke("hotFn", IllegalStateException("boom"))
        expect(failedFn).toBe("hotFn")

        val closable = object : DynamoCompiledModule {
            override val declaration = DynamoModule("m")
            override val tier = DynamoExecutionTier.INTERPRETER
            override val functions = emptyMap<String, DynamoCompiledFunction>()
            override fun getFunction(idOrName: String): DynamoCompiledFunction? = null
            override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? = null
            override fun executeTopLevelInit(): Any? = null
        }
        closable.close()
    }

    it("capsPolymorphicICAtMaxEntriesAndRecordsOverflowsAsMegamorphic") {
        val hooks = DynamoDefaultRuntimeHooks()
        val ic = DynamoPolymorphicIC("x")
        for (i in 0 until DynamoPolymorphicIC.MAX_ENTRIES + 4) {
            ic.recordShape(shapeId = i + 1, slotIndex = 0)
        }
        expect(ic.state).toBe(DynamoPolymorphicIC.State.MEGAMORPHIC)
        expect(ic.entryCount).toBe(DynamoPolymorphicIC.MAX_ENTRIES)
        expect(ic.lookupSlot(1)).toBe(-1)
        ic.setProperty("not-shape", 1, hooks)
        expect(ic.missCount).toBe(1L)
    }
}
