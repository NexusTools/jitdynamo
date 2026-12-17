package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

private class HardeningShapeObj(
    override val dynamoShapeId: Int
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = null
    override fun writeDynamoSlot(slot: Int, value: Any?) = Unit
    override fun resolveDynamoSlot(name: String): Int = -1
}

private open class HardeningHooks : DynamoDefaultRuntimeHooks() {
    var directHandler: ((String, Array<Any?>) -> Any?)? = null
    var instanceOfCalls = 0
    var regexCalls = 0

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        directHandler?.let { return it(functionName, args) }
        return super.callDirect(functionName, args)
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean {
        instanceOfCalls++
        return super.instanceOf(value, target, typeName)
    }

    override fun newInstance(className: String, args: Array<Any?>): Any {
        if (className.endsWith("Bird")) return HardeningShapeObj(701)
        return super.newInstance(className, args)
    }

    override fun resolvePrecompiledRegex(descriptor: DynamoRegexDescriptor): Any {
        regexCalls++
        return "RX:${descriptor.pattern}"
    }
}

@JestSuite
val nativeJitHardeningAndOptimizationTestSuite = jestSuite("NativeJitHardeningAndOptimizationTest") {
    fun strictNativePolicy() = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.NATIVE_JIT
    )

    it("packsModuleFunctionsIntoCodeSlabAndReclaimsAllPagesOnClose") {
        val baseRegions = NativeExecutableMemory.activeRegionCount
        val baseBytes = NativeExecutableMemory.activeAllocatedBytes

        val leafFn = DynamoIrBuilder(
            id = "leaf_mul",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            constI64(rTwo, 2L)
            mulI64(rOut, rX, rTwo)
            ret(rOut)
        }.build()

        val outerFn = DynamoIrBuilder(
            id = "outer_add",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rDoubled = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            callDirect(rDoubled, "leaf_mul", intArrayOf(rX))
            addI64(rOut, rDoubled, rX)
            ret(rOut)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(DynamoModule("SlabMod", functions = listOf(leafFn, outerFn)), HardeningHooks())
            // Both functions share a single 64KB NativeCodeSlab chunk.
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions + 1)
            expect((mod.getFunction("outer_add") as NativeCompiledFunction).compiledCodeSizeBytes > 0).toBe(true)
            expect(mod.invokeFunction("outer_add", arrayOf(14L))).toBe(42L)
            expect(engine.stats.nativeInvocations >= 2L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)

            mod.close()
            expect(engine.activeModuleCount).toBe(0)
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
            expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
        }
        expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
        expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
    }

    it("defersReentrantModuleCloseInsideGuestCallbackWithoutDeadlockOrUaf") {
        val baseRegions = NativeExecutableMemory.activeRegionCount
        val baseBytes = NativeExecutableMemory.activeAllocatedBytes

        val innerLeaf = DynamoIrBuilder(
            id = "inner_leaf",
            params = listOf(DynamoParamDecl("v", DynamoType.I64)),
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rSeven = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rV, 0)
            constI64(rSeven, 7L)
            addI64(rOut, rV, rSeven)
            ret(rOut)
        }.build()

        val driver = DynamoIrBuilder(
            id = "reentrant_driver",
            params = listOf(DynamoParamDecl("v", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rHook = allocReg(DynamoType.Dynamic)
            val rHookI = allocReg(DynamoType.I64)
            val rLeaf = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rV, 0)
            callDirect(rHook, "close_self_hook", intArrayOf(rV))
            unbox(rHookI, rHook, DynamoType.I64)
            callDirect(rLeaf, "inner_leaf", intArrayOf(rV))
            addI64(rOut, rHookI, rLeaf)
            ret(rOut)
        }.build()

        val hooks = HardeningHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(DynamoModule("ReentrantMod", functions = listOf(innerLeaf, driver)), hooks)
            hooks.directHandler = { name, args ->
                if (name == "close_self_hook") {
                    mod.close()
                    expect(mod.isClosed).toBe(true)
                    (args[0] as Long) + 10L
                } else {
                    0L
                }
            }
            // Invoking driver triggers mod.close() mid-flight, finishes cleanly, then reclaims slab on exit!
            val result = mod.invokeFunction("reentrant_driver", arrayOf(5L))
            expect(result).toBe(27L) // (5 + 10) + (5 + 7)
            expect(mod.isClosed).toBe(true)
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
            expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)

            var postCloseEx: DynamoException? = null
            try {
                mod.invokeFunction("inner_leaf", arrayOf(1L))
            } catch (e: DynamoException) {
                postCloseEx = e
            }
            expect(postCloseEx).toBeNotNull()
        }
    }

    it("handlesConcurrentExecutionAndCondvarDrainedCloseSafely") {
        val baseRegions = NativeExecutableMemory.activeRegionCount
        val baseBytes = NativeExecutableMemory.activeAllocatedBytes

        val workerFn = DynamoIrBuilder(
            id = "concurrent_work",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rRx = allocReg(DynamoType.Dynamic)
            val rOne = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            loadPrecompiledRegex(rRx, DynamoRegexDescriptor("^[0-9]+$", "", DynamoRegexDialect.ECMASCRIPT))
            constI64(rOne, 1L)
            addI64(rOut, rX, rOne)
            ret(rOut)
        }.build()

        val hooks = HardeningHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(DynamoModule("ConcurrentMod", functions = listOf(workerFn)), hooks)
            withContext(Dispatchers.Default) {
                coroutineScope {
                    val jobs = (0 until 4).map { workerIdx ->
                        async {
                            for (iter in 0 until 200) {
                                try {
                                    val res = mod.invokeFunction("concurrent_work", arrayOf(iter.toLong()))
                                    expect(res).toBe((iter + 1).toLong())
                                } catch (e: DynamoException) {
                                    expect(mod.isClosed).toBe(true)
                                    break
                                }
                                if (workerIdx == 0 && iter == 40) {
                                    mod.close()
                                }
                            }
                        }
                    }
                    jobs.awaitAll()
                }
            }
            expect(mod.isClosed).toBe(true)
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
            expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)

            var postCloseEx: DynamoException? = null
            try {
                mod.invokeFunction("inner_leaf", arrayOf(1L))
            } catch (e: DynamoException) {
                postCloseEx = e
            }
            expect(postCloseEx).toBeNotNull()
        }
    }

    it("cleansUpPartialModuleResourcesOnCompileModuleFailure") {
        val baseRegions = NativeExecutableMemory.activeRegionCount
        val baseBytes = NativeExecutableMemory.activeAllocatedBytes

        val validFn = DynamoIrBuilder(
            id = "valid_first",
            returnType = DynamoType.I64
        ).apply {
            val r = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(r, 123L)
            ret(r)
        }.build()

        val badGen = DynamoIrBuilder(
            id = "bad_gen_second",
            isGenerator = true,
            returnType = DynamoType.Dynamic
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rD = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(rV, 1L)
            yieldValue(rD, rV)
            retVoid()
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            var caught: DynamoException? = null
            try {
                engine.compileModule(
                    DynamoModule("PartialFailMod", functions = listOf(validFn, badGen)),
                    HardeningHooks()
                )
            } catch (e: DynamoException) {
                caught = e
            }
            expect(caught).toBeNotNull()
            expect(engine.activeModuleCount).toBe(0)
            expect(NativeExecutableMemory.activeRegionCount).toBe(baseRegions)
            expect(NativeExecutableMemory.activeAllocatedBytes).toBe(baseBytes)
        }
    }

    it("guardsTrampolineBoundaryEvenWhenGuestAndWrapExceptionThrow") {
        val fn = DynamoIrBuilder(
            id = "broken_hook_fn",
            returnType = DynamoType.Dynamic
        ).apply {
            val rOut = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            callDirect(rOut, "exploding_hook")
            ret(rOut)
        }.build()

        val brokenHooks = object : HardeningHooks() {
            override fun callDirect(functionName: String, args: Array<Any?>): Any? {
                throw IllegalStateException("primary hook explosion")
            }

            override fun wrapException(throwable: Throwable): Any? {
                throw RuntimeException("secondary wrapException explosion")
            }
        }

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val compiled = engine.compileFunction(fn, brokenHooks)
            var caught: DynamoException? = null
            try {
                compiled.invoke()
            } catch (e: DynamoException) {
                caught = e
            }
            expect(caught).toBeNotNull()
            expect(engine.stats.exceptionsThrown > 0L).toBe(true)
            expect(engine.stats.nativeInvocations).toBe(1L)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("preservesCallerSavedRegistersAcrossCallDirectObjectToPrimitiveUnboxing") {
        val calleeBoxed = DynamoIrBuilder(
            id = "boxed_forty_two",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.Dynamic,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rThirtyTwo = allocReg(DynamoType.I64)
            val rVal = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            constI64(rThirtyTwo, 32L)
            addI64(rVal, rX, rThirtyTwo)
            box(rRes, rVal)
            ret(rRes)
        }.build()

        val callerFn = DynamoIrBuilder(
            id = "caller_unbox_live",
            params = listOf(DynamoParamDecl("seed", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rSeed = allocReg(DynamoType.I64)
            val live = IntArray(8) { allocReg(DynamoType.I64) }
            val rUnboxed = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rSeed, 0)
            for (i in live.indices) {
                constI64(live[i], (i + 1).toLong())
                addI64(live[i], live[i], rSeed)
            }
            // Callee returns Dynamic (OBJ_REF handle), caller expects I64 -> FN_UNBOX_RAW after call.
            callDirect(rUnboxed, "boxed_forty_two", intArrayOf(rSeed))
            constI64(rSum, 0L)
            for (i in live.indices) {
                addI64(rSum, rSum, live[i])
            }
            addI64(rSum, rSum, rUnboxed)
            ret(rSum)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(
                DynamoModule("UnboxPreserveMod", functions = listOf(calleeBoxed, callerFn)),
                HardeningHooks()
            )
            // seed=10 -> sum_{i=1..8} (10 + i) = 80 + 36 = 116; + (10 + 32) = 158
            expect(mod.invokeFunction("caller_unbox_live", arrayOf(10L))).toBe(158L)
            // seed=20 -> sum_{i=1..8} (20 + i) = 160 + 36 = 196; + (20 + 32) = 248
            expect(mod.invokeFunction("caller_unbox_live", arrayOf(20L))).toBe(248L)
            expect(engine.stats.nativeInvocations >= 4L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("throwsDynamoExceptionOnUnboundedNativeRecursionAndClearsCalleeCaughtExceptionFlag") {
        val countdownFn = DynamoIrBuilder(
            id = "countdown",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rPrev = allocReg(DynamoType.I64)
            val rSub = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val base = createBlock("base")
            val rec = createBlock("rec")
            switchToBlock(entry)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            constI64(rOne, 1L)
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.LE)
            branchIfTrue(rCond, base, rec)
            switchToBlock(base)
            ret(rZero)
            switchToBlock(rec)
            subI64(rPrev, rN, rOne)
            callDirect(rSub, "countdown", intArrayOf(rPrev))
            addI64(rOut, rSub, rOne)
            ret(rOut)
        }.build()

        // Callee catches its own exception -> activeFrameSlots[SLOT_EXC_FLAG] must be cleared (H4).
        val innerCaughtFn = DynamoIrBuilder(
            id = "inner_caught",
            returnType = DynamoType.I64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rErr = allocReg(DynamoType.Str)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rVal = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            val tryBlk = createBlock("tryBlk")
            val catchBlk = createBlock("catchBlk")
            switchToBlock(entry)
            jump(tryBlk)
            switchToBlock(tryBlk)
            constStr(rErr, "handled")
            throwEx(rErr)
            switchToBlock(catchBlk)
            catchException(rCaught)
            constI64(rVal, 77L)
            ret(rVal)
            addTryRegion(tryStartBlock = tryBlk, tryEndBlock = tryBlk, catchBlock = catchBlk)
        }.build()

        val callerAfterCaughtFn = DynamoIrBuilder(
            id = "caller_after_caught",
            returnType = DynamoType.I64
        ).apply {
            val rInner = allocReg(DynamoType.I64)
            val rTen = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            callDirect(rInner, "inner_caught")
            constI64(rTen, 10L)
            addI64(rOut, rInner, rTen)
            ret(rOut)
        }.build()

        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(
                DynamoModule("RecursionAndCatchMod", functions = listOf(countdownFn, innerCaughtFn, callerAfterCaughtFn)),
                HardeningHooks()
            )
            expect(mod.invokeFunction("countdown", arrayOf(100L))).toBe(100L)
            var overflowEx: DynamoException? = null
            try {
                mod.invokeFunction("countdown", arrayOf(600L))
            } catch (e: DynamoException) {
                overflowEx = e
            }
            expect(overflowEx).toBeNotNull()
            expect(overflowEx!!.message?.contains("512") == true).toBe(true)

            expect(mod.invokeFunction("caller_after_caught")).toBe(87L)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("recordsPromotionFailureOnceAndDisambiguatesOverloadsAndNestedNamespaces") {
        // 1. H3: Promotion failure callback invoked once on generator promotion attempt with fallback=true.
        val genFn = DynamoIrBuilder(
            id = "gen_promo_fail",
            isGenerator = true,
            returnType = DynamoType.I64
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rIgn = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(rV, 5L)
            yieldValue(rIgn, rV)
            ret(rV)
        }.build()

        var failureEvents = 0
        var failedName: String? = null
        val policy = DynamoTieringPolicy(
            invocationThreshold = 2,
            loopBackEdgeThreshold = 512,
            allowInterpreterFallback = true,
            onPromotionFailure = { name, _ ->
                failureEvents++
                failedName = name
            }
        )
        NativeJitEngine(policy = policy).use { engine ->
            val compiled = engine.compileFunction(genFn, HardeningHooks())
            for (i in 0 until 5) {
                compiled.invoke()
            }
            expect(failureEvents).toBe(1)
            expect(failedName).toBe("gen_promo_fail")
        }

        // 2. M4: Overloaded short names must NOT be aliased in NativeModuleCompileContext.
        val fnA = DynamoIrBuilder(id = "ns.A::compute", name = "compute", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            val e = createBlock("entry")
            switchToBlock(e)
            constI64(r, 1L)
            ret(r)
        }.build()
        val fnB = DynamoIrBuilder(id = "ns.B::compute", name = "compute", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            val e = createBlock("entry")
            switchToBlock(e)
            constI64(r, 2L)
            ret(r)
        }.build()
        val overloadMod = DynamoModule("OverloadMod", functions = listOf(fnA, fnB))
        val compileCtx = NativeModuleCompileContext(overloadMod)
        expect(compileCtx.slotOf("compute")).toBeNull()
        expect(compileCtx.slotOf("ns.A::compute")).toBe(0)
        expect(compileCtx.slotOf("ns.B::compute")).toBe(1)

        // 3. L1: Nested namespace classes & interfaces collected by NativeClassHierarchyTable and fast-pathed in JIT.
        val checkBirdFn = DynamoIrBuilder(
            id = "check_ns_bird",
            returnType = DynamoType.Bool
        ).apply {
            val rObj = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            switchToBlock(entry)
            newInstance(rObj, "Outer.Inner.Bird")
            dynInstanceOf(rOut, rObj, typeName = "Outer.Inner.Flyable")
            ret(rOut)
        }.build()

        val nsMod = DynamoModule(
            name = "NsHierarchyMod",
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "Outer",
                    namespaces = listOf(
                        DynamoNamespaceDecl(
                            name = "Inner",
                            interfaces = listOf(
                                DynamoInterfaceDecl(
                                    name = "Flyable",
                                    packageName = "Outer.Inner"
                                )
                            ),
                            classes = listOf(
                                DynamoClassDecl(
                                    name = "Bird",
                                    packageName = "Outer.Inner",
                                    interfaces = listOf("Outer.Inner.Flyable")
                                )
                            )
                        )
                    )
                )
            ),
            functions = listOf(checkBirdFn)
        )
        val table = NativeClassHierarchyTable(nsMod)
        expect(table.isSubtypeByName("Outer.Inner.Bird", "Outer.Inner.Flyable")).toBe(true)

        val hooks = HardeningHooks()
        NativeJitEngine(policy = strictNativePolicy()).use { engine ->
            val mod = engine.compileModule(nsMod, hooks)
            expect(mod.invokeFunction("check_ns_bird")).toBe(true)
            expect(hooks.instanceOfCalls).toBe(0)
            expect(engine.stats.nativeInvocations).toBe(1L)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("emitsWin64StackProbeForLargeFramesAndBranchlessX64BoolNormalization") {
        // Build a callee with 600 parameter/staging slots so caller's stackReserveBytes >= 4096 on Win64.
        val bigCallee = DynamoIrBuilder(
            id = "big_callee",
            params = List(600) { idx -> DynamoParamDecl("p$idx", DynamoType.I64) },
            returnType = DynamoType.Bool,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rParam = allocReg(DynamoType.I64)
            val rBool = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rParam, 0)
            move(rBool, rParam)
            ret(rBool)
        }.build()

        val bigCaller = DynamoIrBuilder(
            id = "big_caller",
            returnType = DynamoType.Bool
        ).apply {
            val rOne = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            switchToBlock(entry)
            constI64(rOne, 42L)
            callDirect(rOut, "big_callee", IntArray(600) { rOne })
            ret(rOut)
        }.build()

        val mod = DynamoModule("BigFrameMod", functions = listOf(bigCallee, bigCaller))
        val units = NativeIrCompiler(NativeCallingConvention.Win64Abi, optimizationLevel = DynamoOptimizationLevel.O0)
            .compileModule(mod)
        val callerUnit = units.first { it.originalFunction.id == "big_caller" }
        // Verify Win64 probe sequence contains `sub rsp, 4096` (48 81 EC 00 10 00 00) and `mov [rsp], r11` (4C 89 1C 24).
        val code = callerUnit.machineCode
        var foundProbe = false
        for (i in 0..code.size - 11) {
            if (code[i] == 0x48.toByte() &&
                code[i + 1] == 0x81.toByte() &&
                code[i + 2] == 0xEC.toByte() &&
                code[i + 3] == 0x00.toByte() &&
                code[i + 4] == 0x10.toByte() &&
                code[i + 5] == 0x00.toByte() &&
                code[i + 6] == 0x00.toByte() &&
                code[i + 7] == 0x4C.toByte() &&
                code[i + 8] == 0x89.toByte() &&
                code[i + 9] == 0x1C.toByte() &&
                code[i + 10] == 0x24.toByte()
            ) {
                foundProbe = true
                break
            }
        }
        expect(foundProbe).toBe(true)

        // Also execute branchless bool normalization on host target.
        val boolNormFn = DynamoIrBuilder(
            id = "norm_bool",
            params = listOf(DynamoParamDecl("v", DynamoType.I64)),
            returnType = DynamoType.Bool
        ).apply {
            val rV = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.Bool)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rV, 0)
            move(rB, rV)
            ret(rB)
        }.build()

        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O0).use { engine ->
            val compiled = engine.compileFunction(boolNormFn, HardeningHooks())
            expect(compiled.invoke(arrayOf(42L))).toBe(true)
            expect(compiled.invoke(arrayOf(0L))).toBe(false)
            expect(engine.stats.nativeInvocations).toBe(2L)
            expect(engine.stats.interpreterInvocations).toBe(0L)
        }
    }
}
