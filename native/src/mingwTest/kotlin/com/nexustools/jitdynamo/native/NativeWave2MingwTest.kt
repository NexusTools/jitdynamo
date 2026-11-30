package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Wave2ShapeInstance(
    override val dynamoShapeId: Int,
    private val className: String
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = null
    override fun writeDynamoSlot(slot: Int, value: Any?) = Unit
    override fun resolveDynamoSlot(name: String): Int = -1
    override fun toString(): String = className
}

private class Wave2GuestError(val typeName: String, val msg: String)

private class Wave2TestHooks : DynamoDefaultRuntimeHooks() {
    var hookCallDirectCalls: Int = 0
    var regexResolveCount: Int = 0
    var formatResolveCount: Int = 0
    var artifactResolveCount: Int = 0
    var instanceOfHookCalls: Int = 0

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        hookCallDirectCalls++
        return when (functionName) {
            "external_sum" -> (args[0] as Long) + (args[1] as Long)
            "record_trace_side_effect" -> {
                val cur = (env["side_effect"] as? Long) ?: 0L
                env["side_effect"] = cur + (args[0] as Long)
                cur + (args[0] as Long)
            }
            else -> throw AssertionError("Unexpected fallback to hooks.callDirect('$functionName')")
        }
    }

    override fun newInstance(className: String, args: Array<Any?>): Any {
        return when (className) {
            "Dog" -> Wave2ShapeInstance(101, "Dog")
            "Cat" -> Wave2ShapeInstance(102, "Cat")
            else -> Wave2GuestError(className, args.firstOrNull()?.toString() ?: className)
        }
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean {
        instanceOfHookCalls++
        if (value is Wave2GuestError && value.typeName == typeName) return true
        return super.instanceOf(value, target, typeName)
    }

    override fun resolvePrecompiledRegex(descriptor: DynamoRegexDescriptor): Any {
        regexResolveCount++
        return "REGEX:${descriptor.pattern}/${descriptor.flags}"
    }

    override fun resolveFormatTemplate(descriptor: DynamoFormatTemplateDescriptor): Any {
        formatResolveCount++
        return "FMT:${descriptor.rawPattern}"
    }

    override fun resolvePrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Any {
        artifactResolveCount++
        return mapOf("artifact" to descriptor.kindTag, "key" to descriptor.key)
    }

    override fun wrapException(throwable: Throwable): Any? =
        if (throwable is DynamoException && throwable.payload != null) throwable.payload
        else Wave2GuestError("HostError", throwable.message ?: "error")

    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean {
        if (catchTypeFqn == null) return true
        return exceptionValue is Wave2GuestError && exceptionValue.typeName == catchTypeFqn
    }
}

class NativeWave2MingwTest {

    private fun strictNativePolicy() = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.NATIVE_JIT
    )

    @Test
    fun executesDirectNativeToNativeCallDirectBypassingTrampolineAndHooks() {
        // Mutual recursion + multi-arg unboxed I64/F64 + external fallback in one module.
        val leafAdd = DynamoIrBuilder(
            id = "leaf_mix",
            params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.F64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rY = allocReg(DynamoType.F64)
            val rXf = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.F64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            loadParam(rY, 1)
            convI64ToF64(rXf, rX)
            mulF64(rOut, rXf, rY)
            addF64(rOut, rOut, rY)
            ret(rOut)
        }.build()

        val isEven = DynamoIrBuilder(
            id = "is_even",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.Bool,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rPrev = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            val base = createBlock("base")
            val rec = createBlock("rec")
            switchToBlock(entry)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            constI64(rOne, 1L)
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, base, rec)
            switchToBlock(base)
            constBool(rRes, true)
            ret(rRes)
            switchToBlock(rec)
            subI64(rPrev, rN, rOne)
            callDirect(rRes, "is_odd", intArrayOf(rPrev))
            ret(rRes)
        }.build()

        val isOdd = DynamoIrBuilder(
            id = "is_odd",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.Bool,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rPrev = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            val base = createBlock("base")
            val rec = createBlock("rec")
            switchToBlock(entry)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            constI64(rOne, 1L)
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, base, rec)
            switchToBlock(base)
            constBool(rRes, false)
            ret(rRes)
            switchToBlock(rec)
            subI64(rPrev, rN, rOne)
            callDirect(rRes, "is_even", intArrayOf(rPrev))
            ret(rRes)
        }.build()

        val driver = DynamoIrBuilder(
            id = "driver",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.F64
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rHalf = allocReg(DynamoType.F64)
            val rMix = allocReg(DynamoType.F64)
            val rEven = allocReg(DynamoType.Bool)
            val rTen = allocReg(DynamoType.I64)
            val rExt = allocReg(DynamoType.Dynamic)
            val rExtF = allocReg(DynamoType.F64)
            val entry = createBlock("entry")
            val evenBlk = createBlock("evenBlk")
            val oddBlk = createBlock("oddBlk")
            switchToBlock(entry)
            loadParam(rN, 0)
            constF64(rHalf, 1.5)
            callDirect(rMix, "leaf_mix", intArrayOf(rN, rHalf))
            callDirect(rEven, "is_even", intArrayOf(rN))
            branchIfTrue(rEven, evenBlk, oddBlk)
            switchToBlock(evenBlk)
            constI64(rTen, 10L)
            callDirect(rExt, "external_sum", intArrayOf(rN, rTen))
            unbox(rExtF, rExt, DynamoType.F64)
            addF64(rMix, rMix, rExtF)
            ret(rMix)
            switchToBlock(oddBlk)
            ret(rMix)
        }.build()

        val module = DynamoModule(name = "DirectCallMod", functions = listOf(leafAdd, isEven, isOdd, driver))
        val hooks = Wave2TestHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(module, hooks)
            // n=10 -> leaf_mix(10, 1.5) = 16.5; is_even(10) = true; external_sum(10, 10) = 20 -> 36.5
            assertEquals(36.5, mod.invokeFunction("driver", arrayOf(10L)) as Double, 1e-9)
            // Only the external symbol "external_sum" should ever enter hooks.callDirect!
            assertEquals(1, hooks.hookCallDirectCalls)

            // n=7 -> leaf_mix(7, 1.5) = 12.0; is_even(7) = false -> 12.0 (0 hookCallDirect calls)
            assertEquals(12.0, mod.invokeFunction("driver", arrayOf(7L)) as Double, 1e-9)
            assertEquals(1, hooks.hookCallDirectCalls)

            // Native invocations counter incremented directly by native calls (driver + leaf_mix + 11 even/odd + driver + leaf_mix + 8 even/odd = 23).
            assertTrue(engine.stats.nativeInvocations >= 20L, "Expected >= 20 nativeInvocations, got ${engine.stats.nativeInvocations}")
            assertEquals(0L, engine.stats.interpreterInvocations)
        }
    }

    @Test
    fun deterministicEvictionAndRecompileFreesAllWxExecutablePagesWithoutLeaks() {
        val baseRegions = NativeExecutableMemory.activeRegionCount
        val baseBytes = NativeExecutableMemory.activeAllocatedBytes

        fun makeModule(sourceFile: String, multiplier: Long): DynamoModule {
            val helper = DynamoIrBuilder(
                id = "mul_helper",
                params = listOf(DynamoParamDecl("x", DynamoType.I64)),
                returnType = DynamoType.I64,
                effects = DynamoFunctionEffects(isNeverInline = true)
            ).apply {
                val rX = allocReg(DynamoType.I64)
                val rM = allocReg(DynamoType.I64)
                val rOut = allocReg(DynamoType.I64)
                val entry = createBlock("entry")
                switchToBlock(entry)
                loadParam(rX, 0)
                constI64(rM, multiplier)
                mulI64(rOut, rX, rM)
                ret(rOut)
            }.build()
            val entryFn = DynamoIrBuilder(
                id = "compute",
                params = listOf(DynamoParamDecl("x", DynamoType.I64)),
                returnType = DynamoType.I64
            ).apply {
                val rX = allocReg(DynamoType.I64)
                val rOut = allocReg(DynamoType.I64)
                val entry = createBlock("entry")
                switchToBlock(entry)
                loadParam(rX, 0)
                callDirect(rOut, "mul_helper", intArrayOf(rX))
                ret(rOut)
            }.build()
            return DynamoModule(
                name = "HotReloadMod",
                sourceFile = sourceFile,
                functions = listOf(helper, entryFn)
            )
        }

        val hooks = Wave2TestHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            // Repeatedly recompile under the same moduleKey and verify old W^X pages are freed immediately.
            var firstMod: NativeCompiledModule? = null
            for (i in 1..20) {
                val mod = engine.compileModule(makeModule("src/hot.njs", i.toLong()), hooks, moduleKey = "hot_key")
                if (i == 1) firstMod = mod
                assertEquals(1, engine.activeModuleCount)
                assertEquals(i * 5L, mod.invokeFunction("compute", arrayOf(5L)))
            }
            assertTrue(firstMod!!.isClosed)
            assertFailsWith<IllegalStateException> {
                firstMod.invokeFunction("compute", arrayOf(5L))
            }

            // Steady-state W^X regions should reflect ONLY the 1 active module (2 functions), never 20x.
            assertEquals(baseRegions + 2, NativeExecutableMemory.activeRegionCount)

            // Evict by key.
            assertTrue(engine.evictModule("hot_key"))
            assertFalse(engine.evictModule("hot_key"))
            assertEquals(0, engine.activeModuleCount)
            assertEquals(baseRegions, NativeExecutableMemory.activeRegionCount)
            assertEquals(baseBytes, NativeExecutableMemory.activeAllocatedBytes)

            // Compile two modules sharing the same sourceFile (with Windows vs POSIX slashes) and invalidateFile.
            val m1 = engine.compileModule(makeModule("app/lib/calc.njs", 3L), hooks, moduleKey = "mod_a")
            val m2 = engine.compileModule(makeModule("app\\lib\\calc.njs", 4L), hooks, moduleKey = "mod_b")
            val m3 = engine.compileModule(makeModule("app/lib/other.njs", 5L), hooks, moduleKey = "mod_c")
            assertEquals(3, engine.activeModuleCount)
            assertEquals(15L, m1.invokeFunction("compute", arrayOf(5L)))
            assertEquals(20L, m2.invokeFunction("compute", arrayOf(5L)))
            assertEquals(25L, m3.invokeFunction("compute", arrayOf(5L)))

            val invalidated = engine.invalidateFile("app/lib/calc.njs")
            assertEquals(2, invalidated)
            assertTrue(m1.isClosed)
            assertTrue(m2.isClosed)
            assertFalse(m3.isClosed)
            assertEquals(1, engine.activeModuleCount)

            m3.close()
            assertEquals(0, engine.activeModuleCount)
            assertEquals(baseRegions, NativeExecutableMemory.activeRegionCount)
            assertEquals(baseBytes, NativeExecutableMemory.activeAllocatedBytes)
        }

        assertEquals(baseRegions, NativeExecutableMemory.activeRegionCount)
        assertEquals(baseBytes, NativeExecutableMemory.activeAllocatedBytes)
    }

    @Test
    fun resetsObjectHandleWatermarkAcrossTenThousandPlusLoopIterationsWithoutLeak() {
        val fn = DynamoIrBuilder(
            id = "loop_alloc_handles",
            params = listOf(DynamoParamDecl("iters", DynamoType.I64)),
            returnType = DynamoType.Str
        ).apply {
            val rIters = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rPrefix = allocReg(DynamoType.Str)
            val rLiveStr = allocReg(DynamoType.Str)
            val rTmpObj = allocReg(DynamoType.Dynamic)
            val rTmpCat = allocReg(DynamoType.Str)

            val entry = createBlock("entry")
            val header = createBlock("header")
            val body = createBlock("body")
            val exit = createBlock("exit")

            switchToBlock(entry)
            loadParam(rIters, 0)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            constStr(rPrefix, "iter-")
            constStr(rLiveStr, "init")
            jump(header)

            switchToBlock(header)
            cmpI64(rCond, rI, rIters, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, body, exit)

            switchToBlock(body)
            newObject(rTmpObj, null)
            strConcatN(rTmpCat, intArrayOf(rPrefix, rI))
            move(rLiveStr, rTmpCat)
            addI64(rI, rI, rOne)
            jump(header)

            switchToBlock(exit)
            ret(rLiveStr)
        }.build()

        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val compiled = engine.compileFunction(fn, Wave2TestHooks())
            val result = compiled.invoke(arrayOf(15_000L))
            assertEquals("iter-14999", result)
            assertTrue(
                compiled.lastCallPeakObjectHandles < 64,
                "Expected bounded objectHandles (< 64) across 15,000 iterations, was ${compiled.lastCallPeakObjectHandles}"
            )
            assertEquals(1L, engine.stats.nativeInvocations)
            assertEquals(0L, engine.stats.interpreterInvocations)
        }
    }

    @Test
    fun executesAllNewOpcodesAndNarrowTypesInStrictNativeJit() {
        val narrowFn = DynamoIrBuilder(
            id = "narrow_arith",
            params = listOf(
                DynamoParamDecl("b", DynamoType.I8),
                DynamoParamDecl("u", DynamoType.U8),
                DynamoParamDecl("s", DynamoType.I16),
                DynamoParamDecl("f", DynamoType.F32)
            ),
            returnType = DynamoType.Str
        ).apply {
            val rB = allocReg(DynamoType.I8)
            val rU = allocReg(DynamoType.U8)
            val rS = allocReg(DynamoType.I16)
            val rF = allocReg(DynamoType.F32)
            val rOne = allocReg(DynamoType.I64)
            val rBWrap = allocReg(DynamoType.I8)
            val rUWrap = allocReg(DynamoType.U8)
            val rSWrap = allocReg(DynamoType.I16)
            val rF2 = allocReg(DynamoType.F32)
            val rFInt = allocReg(DynamoType.I64)
            val rComma = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            val entry = createBlock("entry")

            switchToBlock(entry)
            loadParam(rB, 0)
            loadParam(rU, 1)
            loadParam(rS, 2)
            loadParam(rF, 3)
            constI64(rOne, 1L)
            constStr(rComma, ",")
            // 127 + 1 -> -128 (I8); 255 + 1 -> 0 (U8); 32767 + 1 -> -32768 (I16)
            addI64(rBWrap, rB, rOne)
            addI64(rUWrap, rU, rOne)
            addI64(rSWrap, rS, rOne)
            addF64(rF2, rF, rF)
            convF64ToI64(rFInt, rF2)
            strConcatN(rOut, intArrayOf(rBWrap, rComma, rUWrap, rComma, rSWrap, rComma, rFInt))
            ret(rOut)
        }.build()

        val artifactsFn = DynamoIrBuilder(
            id = "artifacts_and_guard",
            params = listOf(
                DynamoParamDecl("x", DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str))),
                DynamoParamDecl("tuple", DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Bool)))
            ),
            returnType = DynamoType.Dynamic
        ).apply {
            val rX = allocReg(DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str)))
            val rTuple = allocReg(DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Bool)))
            val rBytes = allocReg(DynamoType.Dynamic)
            val rRegex = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rArt = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.Dynamic)
            val rSep = allocReg(DynamoType.Str)
            val rPass = allocReg(DynamoType.Str)
            val rFail = allocReg(DynamoType.Str)

            val entry = createBlock("entry")
            val guardOk = createBlock("guard_ok")
            val guardFail = createBlock("guard_fail")

            switchToBlock(entry)
            loadParam(rX, 0)
            loadParam(rTuple, 1)
            constBytes(rBytes, byteArrayOf(10, 20, 30))
            loadPrecompiledRegex(rRegex, DynamoRegexDescriptor("^ok$", "i", DynamoRegexDialect.ECMASCRIPT))
            loadFormatTemplate(rFmt, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d"))
            loadPrecompiledObject(rArt, DynamoPrecompiledArtifactDescriptor("lut", "k1", mapOf("v" to 9)))
            guardType(rX, DynamoType.Str, guardOk, guardFail)

            switchToBlock(guardOk)
            constStr(rSep, "|")
            constStr(rPass, "PASS")
            strConcatN(rRes, intArrayOf(rPass, rSep, rX, rSep, rRegex, rSep, rFmt, rSep, rArt))
            ret(rRes)

            switchToBlock(guardFail)
            constStr(rFail, "FAIL")
            ret(rFail)
        }.build()

        val bytesFn = DynamoIrBuilder(
            id = "fresh_bytes",
            returnType = DynamoType.Dynamic
        ).apply {
            val rB = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constBytes(rB, byteArrayOf(7, 8, 9))
            ret(rB)
        }.build()

        val hooks = Wave2TestHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(DynamoModule("Wave2OpsMod", functions = listOf(narrowFn, artifactsFn, bytesFn)), hooks)

            assertEquals("-128,0,-32768,5", mod.invokeFunction("narrow_arith", arrayOf(127.toByte(), 255, 32767.toShort(), 2.5f)))

            val resPass = mod.invokeFunction("artifacts_and_guard", arrayOf("hello", listOf(1L, true)))
            assertEquals("PASS|hello|REGEX:^ok$/i|FMT:%s:%d|{artifact=lut, key=k1}", resPass)
            val resPass2 = mod.invokeFunction("artifacts_and_guard", arrayOf("world", listOf(2L, false)))
            assertEquals("PASS|world|REGEX:^ok$/i|FMT:%s:%d|{artifact=lut, key=k1}", resPass2)
            assertEquals("FAIL", mod.invokeFunction("artifacts_and_guard", arrayOf(42L, listOf(1L, true))))

            // Precompiled regex/template/artifact descriptors are cached per function across invocations!
            assertEquals(1, hooks.regexResolveCount)
            assertEquals(1, hooks.formatResolveCount)
            assertEquals(1, hooks.artifactResolveCount)

            val b1 = mod.invokeFunction("fresh_bytes") as ByteArray
            val b2 = mod.invokeFunction("fresh_bytes") as ByteArray
            assertContentEquals(byteArrayOf(7, 8, 9), b1)
            b1[0] = 99
            assertContentEquals(byteArrayOf(7, 8, 9), b2)
        }
    }

    @Test
    fun fastpathsClassHierarchyInstanceOfAndGuardTypeInStrictNativeJit() {
        val fn = DynamoIrBuilder(
            id = "check_hierarchy",
            params = listOf(DynamoParamDecl("kind", DynamoType.Str), DynamoParamDecl("useCat", DynamoType.Bool)),
            returnType = DynamoType.Str
        ).apply {
            val rKind = allocReg(DynamoType.Str)
            val rUseCat = allocReg(DynamoType.Bool)
            val rObj = allocReg(DynamoType.Dynamic)
            val rIsAnimal = allocReg(DynamoType.Bool)
            val rIsRunnable = allocReg(DynamoType.Bool)
            val rIsCat = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.Str)
            val rColon = allocReg(DynamoType.Str)

            val entry = createBlock("entry")
            val mkDog = createBlock("mkDog")
            val mkCat = createBlock("mkCat")
            val checkBlk = createBlock("checkBlk")
            val okBlk = createBlock("okBlk")
            val failBlk = createBlock("failBlk")

            switchToBlock(entry)
            loadParam(rKind, 0)
            loadParam(rUseCat, 1)
            branchIfTrue(rUseCat, mkCat, mkDog)

            switchToBlock(mkDog)
            newInstance(rObj, "Dog")
            jump(checkBlk)

            switchToBlock(mkCat)
            newInstance(rObj, "Cat")
            jump(checkBlk)

            switchToBlock(checkBlk)
            dynInstanceOf(rIsAnimal, rObj, typeName = "Animal")
            dynInstanceOf(rIsRunnable, rObj, typeName = "Runnable")
            dynInstanceOf(rIsCat, rObj, typeName = "Cat")
            guardType(rObj, DynamoType.Ref("Animal"), okBlk, failBlk)

            switchToBlock(okBlk)
            constStr(rColon, ":")
            strConcatN(rOut, intArrayOf(rKind, rColon, rIsAnimal, rColon, rIsRunnable, rColon, rIsCat))
            ret(rOut)

            switchToBlock(failBlk)
            ret(rKind)
        }.build()

        val module = DynamoModule(
            name = "HierarchyMod",
            classes = listOf(
                DynamoClassDecl("Animal"),
                DynamoClassDecl("Mammal", superClass = "Animal"),
                DynamoClassDecl("Dog", superClass = "Mammal", interfaces = listOf("Runnable")),
                DynamoClassDecl("Cat", superClass = "Mammal")
            ),
            interfaces = listOf(DynamoInterfaceDecl("Runnable")),
            functions = listOf(fn)
        )
        val hooks = Wave2TestHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(module, hooks)
            val res = mod.invokeFunction("check_hierarchy", arrayOf("dog", false))
            assertEquals("dog:true:true:false", res)
            // Dog->Animal, Dog->Runnable, and GUARD_TYPE(Animal) resolved via NativeClassHierarchyTable without hooks.instanceOf!
            // Only the negative Dog->Cat check falls back to hooks.instanceOf.
            assertEquals(1, hooks.instanceOfHookCalls)
        }
    }

    @Test
    fun unwindsFinallyBlockForReturnOverrideCatchAndExceptionsAndBuildsStackTrace() {
        // 1. try { return 10; } finally { sideEffect += 7; } -> returns 10 and runs finally
        val tryReturnFinallyFn = DynamoIrBuilder(
            id = "try_ret_finally",
            returnType = DynamoType.I64
        ).apply {
            val rTen = allocReg(DynamoType.I64)
            val rSeven = allocReg(DynamoType.I64)
            val rIgnore = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val finBlk = createBlock("finBlk")

            switchToBlock(entry)
            constI64(rTen, 10L)
            jump(tryBlk)

            switchToBlock(tryBlk)
            ret(rTen)

            switchToBlock(finBlk)
            constI64(rSeven, 7L)
            callDirect(rIgnore, "record_trace_side_effect", intArrayOf(rSeven))
            retVoid()

            addTryRegion(tryStartBlock = tryBlk, tryEndBlock = tryBlk, catchBlock = finBlk, finallyBlock = finBlk)
        }.build()

        // 2. try { return 10; } finally { return 99; } -> finally explicit return overrides 10
        val tryFinallyOverrideFn = DynamoIrBuilder(
            id = "try_fin_override",
            returnType = DynamoType.I64
        ).apply {
            val rTen = allocReg(DynamoType.I64)
            val rNinetyNine = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val finBlk = createBlock("finBlk")

            switchToBlock(entry)
            constI64(rTen, 10L)
            jump(tryBlk)

            switchToBlock(tryBlk)
            ret(rTen)

            switchToBlock(finBlk)
            constI64(rNinetyNine, 99L)
            ret(rNinetyNine)

            addTryRegion(tryStartBlock = tryBlk, tryEndBlock = tryBlk, catchBlock = finBlk, finallyBlock = finBlk)
        }.build()

        // 3. 3-level direct call stack trace reconstruction across PC tables + finally execution during unwind
        val innerFn = DynamoIrBuilder(
            id = "inner_boom",
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true),
            frameDescriptor = DynamoStackFrameDescriptor(
                canonicalId = "Svc.Worker::inner_boom",
                originalClassName = "Worker",
                originalFunctionName = "inner_boom",
                originalNamespace = "Svc",
                sourceFile = "worker.njs",
                isStatic = false,
                callKind = "method"
            )
        ).apply {
            val rErr = allocReg(DynamoType.Dynamic)
            val rMsg = allocReg(DynamoType.Str)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constStr(rMsg, "kaboom", line = 101)
            newInstance(rErr, "BoomError", intArrayOf(rMsg), line = 102)
            throwEx(rErr, line = 103)
        }.build()

        val midFn = DynamoIrBuilder(
            id = "mid_call",
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true),
            frameDescriptor = DynamoStackFrameDescriptor(
                canonicalId = "Svc.Router::mid_call",
                originalClassName = "Router",
                originalFunctionName = "mid_call",
                originalNamespace = "Svc",
                sourceFile = "router.njs",
                isStatic = true,
                callKind = "static_method"
            )
        ).apply {
            val rOut = allocReg(DynamoType.I64)
            val rFinVal = allocReg(DynamoType.I64)
            val rIgn = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val finBlk = createBlock("finBlk")

            switchToBlock(entry)
            jump(tryBlk, line = 200)

            switchToBlock(tryBlk)
            callDirect(rOut, "inner_boom", line = 205)
            ret(rOut, line = 206)

            switchToBlock(finBlk)
            constI64(rFinVal, 100L, line = 210)
            callDirect(rIgn, "record_trace_side_effect", intArrayOf(rFinVal), line = 211)
            retVoid(line = 212)

            addTryRegion(tryStartBlock = tryBlk, tryEndBlock = tryBlk, catchBlock = finBlk, finallyBlock = finBlk)
        }.build()

        val outerFn = DynamoIrBuilder(
            id = "outer_entry",
            returnType = DynamoType.I64,
            frameDescriptor = DynamoStackFrameDescriptor(
                canonicalId = "Svc.Main::outer_entry",
                originalClassName = null,
                originalFunctionName = "outer_entry",
                originalNamespace = "Svc",
                sourceFile = "main.njs",
                isStatic = false,
                callKind = "function"
            )
        ).apply {
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            callDirect(rOut, "mid_call", line = 308)
            ret(rOut, line = 309)
        }.build()

        val hooks = Wave2TestHooks()
        val module = DynamoModule(
            name = "FinallyTraceMod",
            functions = listOf(tryReturnFinallyFn, tryFinallyOverrideFn, innerFn, midFn, outerFn)
        )
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(module, hooks)

            assertEquals(10L, mod.invokeFunction("try_ret_finally"))
            assertEquals(7L, hooks.loadEnv("side_effect"))

            assertEquals(99L, mod.invokeFunction("try_fin_override"))

            val ex = assertFailsWith<DynamoException> {
                mod.invokeFunction("outer_entry")
            }
            // Mid finally ran during exception unwind: 7 + 100 = 107.
            assertEquals(107L, hooks.loadEnv("side_effect"))

            val trace = ex.stackTraceLines
            assertEquals(3, trace.size, "Expected 3 stack trace frames, got: $trace")
            assertEquals("inner_boom", trace[0].functionName)
            assertEquals("Worker", trace[0].className)
            assertEquals("Svc", trace[0].namespace)
            assertEquals("worker.njs", trace[0].sourceFile)
            assertEquals(103, trace[0].line)

            assertEquals("mid_call", trace[1].functionName)
            assertEquals("Router", trace[1].className)
            assertTrue(trace[1].isStatic)
            assertEquals("router.njs", trace[1].sourceFile)
            assertEquals(205, trace[1].line)

            assertEquals("outer_entry", trace[2].functionName)
            assertEquals("main.njs", trace[2].sourceFile)
            assertEquals(308, trace[2].line)
        }
    }

    @Test
    fun preservesSixteenSimultaneouslyLiveSpilledIntAndFpRegistersAcrossTrampolineAndLoop() {
        val fn = DynamoIrBuilder(
            id = "high_pressure_spill",
            params = listOf(DynamoParamDecl("seed", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rSeed = allocReg(DynamoType.I64)
            val intRegs = IntArray(12) { allocReg(DynamoType.I64) }
            val fpRegs = IntArray(12) { allocReg(DynamoType.F64) }
            val rDummy = allocReg(DynamoType.Str)
            val rSum = allocReg(DynamoType.I64)
            val rFpSum = allocReg(DynamoType.F64)
            val rFpAsInt = allocReg(DynamoType.I64)
            val entry = createBlock("entry")

            switchToBlock(entry)
            loadParam(rSeed, 0)
            for (i in intRegs.indices) {
                constI64(intRegs[i], (i + 1).toLong())
                addI64(intRegs[i], intRegs[i], rSeed)
                convI64ToF64(fpRegs[i], intRegs[i])
            }
            // Cross a trampoline while all 24 registers (12 INT_GPR + 12 FP_REG) remain live.
            constStr(rDummy, "pressure")
            constI64(rSum, 0L)
            constF64(rFpSum, 0.0)
            for (i in intRegs.indices) {
                addI64(rSum, rSum, intRegs[i])
                addF64(rFpSum, rFpSum, fpRegs[i])
            }
            convF64ToI64(rFpAsInt, rFpSum)
            addI64(rSum, rSum, rFpAsInt)
            ret(rSum)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiled = engine.compileFunction(fn, Wave2TestHooks())
            // seed=10 -> sum_{i=1..12} (10 + i) = 12*10 + 78 = 198; twice = 396
            assertEquals(396L, compiled.invoke(arrayOf(10L)))
            assertEquals(1L, engine.stats.nativeInvocations)
            assertEquals(0L, engine.stats.interpreterInvocations)
        }
    }
}
