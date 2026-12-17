package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private class OverridingTestHooks : DynamoDefaultRuntimeHooks() {
    val binaryCalls = AtomicInteger(0)
    val compareCalls = AtomicInteger(0)
    val backEdgeCalls = AtomicInteger(0)

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        binaryCalls.incrementAndGet()
        if (opcode == DynamoOpcode.DYN_ADD && left is Long && right is Long) {
            return left + right + 1000L
        }
        return super.dynamicBinary(opcode, left, right)
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        compareCalls.incrementAndGet()
        if (opcode == DynamoOpcode.DYN_LT && left is Long && right is Long) {
            return left > right
        }
        return super.dynamicCompare(opcode, left, right)
    }

    override fun onLoopBackEdge() {
        backEdgeCalls.incrementAndGet()
    }
}

private class RestrictedFieldBean {
    @JvmField
    val publicValue: Long = 10L
    private val hiddenSecret: Long = 99L
}

private fun extractMethodDescriptors(classBytes: ByteArray): List<String> {
    val dis = DataInputStream(ByteArrayInputStream(classBytes))
    check(dis.readInt() == 0xCAFEBABE.toInt())
    dis.readUnsignedShort()
    dis.readUnsignedShort()
    val cpCount = dis.readUnsignedShort()
    val utf8s = HashMap<Int, String>()
    var i = 1
    while (i < cpCount) {
        when (val tag = dis.readUnsignedByte()) {
            1 -> utf8s[i] = dis.readUTF()
            3, 4 -> dis.readInt()
            5, 6 -> {
                dis.readLong()
                i++
            }
            7, 8, 16 -> dis.readUnsignedShort()
            9, 10, 11, 12, 18 -> {
                dis.readUnsignedShort()
                dis.readUnsignedShort()
            }
            15 -> {
                dis.readUnsignedByte()
                dis.readUnsignedShort()
            }
            else -> error("Unknown constant pool tag $tag")
        }
        i++
    }
    return utf8s.values.toList()
}

@JestSuite
val jvmLaneJdBVerificationSuite = jestSuite("JvmLaneJdBVerificationTest") {
    it("testJvmJavacTierExecutionAndLazyInitialization") {
        val hooks = DynamoDefaultRuntimeHooks()
        val bytecodeEngine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE)
        )
        expect(bytecodeEngine.isJavaCompilerInitialized).toBe(false)

        val initFn = DynamoIrBuilder(
            id = "moduleInit",
            name = "topLevelInit",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 77L)
            ret(r)
        }.build()

        val addFn = DynamoIrBuilder(
            id = "javacAdd",
            name = "javacAdd",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val sum = allocReg(DynamoType.I64)
            loadParam(a, 0)
            loadParam(b, 1)
            addI64(sum, a, b)
            ret(sum)
        }.build()

        val nsFn = DynamoIrBuilder(
            id = "nsDouble",
            name = "nsDouble",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val x = allocReg(DynamoType.I64)
            val two = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            loadParam(x, 0)
            constI64(two, 2L)
            mulI64(out, x, two)
            ret(out)
        }.build()

        val dynFn = DynamoIrBuilder(
            id = "javacDynAdd",
            name = "javacDynAdd",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.Dynamic)
            val b = allocReg(DynamoType.Dynamic)
            val out = allocReg(DynamoType.Dynamic)
            loadParam(a, 0)
            loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_ADD, out, a, b)
            ret(out)
        }.build()

        val clsCtor = DynamoIrBuilder("Box.<init>", "<init>", returnType = DynamoType.Void).apply {
            createBlock("entry")
            retVoid()
        }.build()
        val clsMethod = DynamoIrBuilder(
            id = "Box.scale",
            name = "scale",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val n = allocReg(DynamoType.I64)
            val factor = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)
            loadParam(n, 0)
            constI64(factor, 10L)
            mulI64(out, n, factor)
            ret(out)
        }.build()

        val boxClass = DynamoClassDecl(
            name = "ScaleBox",
            packageName = "com.example.javacexec",
            constructors = listOf(DynamoConstructorDecl(function = clsCtor)),
            methods = listOf(DynamoMethodDecl(name = "scale", function = clsMethod))
        )

        val module = DynamoModule(
            name = "JavacTierMod",
            packageName = "com.example.javacexec",
            classes = listOf(boxClass),
            namespaces = listOf(DynamoNamespaceDecl(name = "MathNs", functions = listOf(nsFn))),
            functions = listOf(addFn, dynFn),
            topLevelInit = initFn
        )

        val sharedCache = JvmBytecodeCache()
        val bcEngine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            bytecodeCache = sharedCache
        )
        val javacEngine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_JAVAC),
            bytecodeCache = sharedCache
        )
        expect(javacEngine.isJavaCompilerInitialized).toBe(false)

        val bcCompiled = bcEngine.compileModule(module, hooks)
        expect(bcCompiled.tier).toBe(DynamoExecutionTier.JVM_BYTECODE)
        expect(javacEngine.isJavaCompilerInitialized).toBe(false)

        val customHooks = OverridingTestHooks()
        val compiled = javacEngine.compileModule(module, customHooks)
        expect(javacEngine.isJavaCompilerInitialized).toBe(true)
        expect(compiled.tier).toBe(DynamoExecutionTier.JVM_JAVAC)
        expect(compiled.cacheHit).toBe(false)
        expect(compiled.executeTopLevelInit()).toBe(77L)
        expect(compiled.invokeFunction("javacAdd", arrayOf(19L, 23L))).toBe(42L)
        expect(compiled.invokeFunction("nsDouble", arrayOf(21L))).toBe(42L)
        expect(compiled.invokeFunction("javacDynAdd", arrayOf(5L, 6L))).toBe(1011L)
        expect(customHooks.binaryCalls.get()).toBe(1)

        val boxCls = compiled.loadedClasses.getValue("com.example.javacexec.ScaleBox")
        val boxInst = boxCls.getConstructor().newInstance()
        expect(compiled.invokeFunction("Box.scale", arrayOf(4L), receiver = boxInst)).toBe(40L)

        val directHandle = compiled.resolveDirectMethodHandle("javacAdd")
        expect(directHandle).toBeNotNull()
        expect(directHandle!!.invoke(10L, 15L)).toBe(25L)

        val cachedJavac = javacEngine.compileModule(module, hooks)
        expect(cachedJavac.cacheHit).toBe(true)
        expect(cachedJavac.tier).toBe(DynamoExecutionTier.JVM_JAVAC)
        expect(cachedJavac.invokeFunction("javacAdd", arrayOf(1L, 2L))).toBe(3L)

        bcCompiled.close()
        compiled.close()
        cachedJavac.close()
    }

    it("testWithHooksSwitchPointAfterInvokedynamicWarmupAndPrimitiveDescriptors") {
        val defaultHooks = DynamoDefaultRuntimeHooks()
        val engine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            optimizationLevel = DynamoOptimizationLevel.O0
        )

        val fn = DynamoIrBuilder(
            id = "indyHooksFn",
            name = "indyHooksFn",
            params = listOf(
                DynamoParamDecl("x", DynamoType.I64),
                DynamoParamDecl("y", DynamoType.I64),
                DynamoParamDecl("dx", DynamoType.F64),
                DynamoParamDecl("dy", DynamoType.F64),
                DynamoParamDecl("bx", DynamoType.Dynamic),
                DynamoParamDecl("by", DynamoType.Dynamic)
            ),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val x = allocReg(DynamoType.I64)
            val y = allocReg(DynamoType.I64)
            val dx = allocReg(DynamoType.F64)
            val dy = allocReg(DynamoType.F64)
            val bx = allocReg(DynamoType.Dynamic)
            val by = allocReg(DynamoType.Dynamic)

            val primSum = allocReg(DynamoType.I64)
            val primDoubleSum = allocReg(DynamoType.F64)
            val primCmp = allocReg(DynamoType.Bool)
            val boxedSum = allocReg(DynamoType.Dynamic)
            val doubleI64 = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)

            loadParam(x, 0)
            loadParam(y, 1)
            loadParam(dx, 2)
            loadParam(dy, 3)
            loadParam(bx, 4)
            loadParam(by, 5)

            dynBinary(DynamoOpcode.DYN_ADD, primSum, x, y)
            dynBinary(DynamoOpcode.DYN_ADD, primDoubleSum, dx, dy)
            dynBinary(DynamoOpcode.DYN_LT, primCmp, x, y)
            dynBinary(DynamoOpcode.DYN_ADD, boxedSum, bx, by)
            convF64ToI64(doubleI64, primDoubleSum)
            addI64(out, primSum, doubleI64)
            ret(out)
        }.build()

        val module = DynamoModule(
            name = "IndySwitchPointMod",
            packageName = "com.example.sp",
            functions = listOf(fn)
        )
        val compiled = engine.compileModule(module, defaultHooks)

        val allPoolUtf8s = compiled.classBytes.values.flatMap { extractMethodDescriptors(it) }
        expect("(JJ)J" in allPoolUtf8s).toBe(true)
        expect("(DD)D" in allPoolUtf8s).toBe(true)
        expect("(JJ)Z" in allPoolUtf8s).toBe(true)

        val addOnlyFn = DynamoIrBuilder(
            id = "addOnlyPrim",
            name = "addOnlyPrim",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val s = allocReg(DynamoType.I64)
            loadParam(a, 0)
            loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_ADD, s, a, b)
            ret(s)
        }.build()

        val cmpOnlyFn = DynamoIrBuilder(
            id = "cmpOnlyPrim",
            name = "cmpOnlyPrim",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.Bool
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val c = allocReg(DynamoType.Bool)
            loadParam(a, 0)
            loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_LT, c, a, b)
            ret(c)
        }.build()

        val spMod = compiled.let {
            it.close()
            engine.compileModule(
                DynamoModule(
                    name = "IndySwitchPointMod2",
                    packageName = "com.example.sp",
                    functions = listOf(fn, addOnlyFn, cmpOnlyFn)
                ),
                defaultHooks
            )
        }

        // Warm up invokedynamic call sites thoroughly before any hook override.
        repeat(100) {
            expect(spMod.invokeFunction("addOnlyPrim", arrayOf(2L, 3L))).toBe(5L)
            expect(spMod.invokeFunction("cmpOnlyPrim", arrayOf(2L, 3L))).toBe(true)
            expect(spMod.invokeFunction("indyHooksFn", arrayOf(2L, 3L, 1.0, 4.0, 1L, 2L))).toBe(10L)
        }
        expect(JvmHooksContext.currentHooksOrNull()).toBeNull()
        expect(JvmHooksContext.hooksOverrideSwitchPoint.hasBeenInvalidated()).toBe(false)

        val overrideHooks = OverridingTestHooks()
        JvmHooksContext.withHooks(overrideHooks) {
            expect(JvmHooksContext.anyThreadHooksOverridden).toBe(true)
            expect(JvmHooksContext.hasThreadLocalHookStack()).toBe(true)
            expect(spMod.invokeFunction("addOnlyPrim", arrayOf(2L, 3L))).toBe(1005L)
            expect(spMod.invokeFunction("cmpOnlyPrim", arrayOf(2L, 3L))).toBe(false)
            expect(overrideHooks.binaryCalls.get() > 0).toBe(true)
            expect(overrideHooks.compareCalls.get() > 0).toBe(true)
        }

        // ThreadLocal.remove() cleaned up after withHooks exit, and fast default behavior restored.
        expect(JvmHooksContext.hasThreadLocalHookStack()).toBe(false)
        expect(spMod.invokeFunction("addOnlyPrim", arrayOf(2L, 3L))).toBe(5L)
        expect(spMod.invokeFunction("cmpOnlyPrim", arrayOf(2L, 3L))).toBe(true)

        // Concurrent withHooks safety: while worker thread holds override, SwitchPoint stays invalidated.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerHooks = OverridingTestHooks()
        val worker = Thread {
            JvmHooksContext.withHooks(workerHooks) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        worker.start()
        expect(entered.await(5, TimeUnit.SECONDS)).toBe(true)
        expect(JvmHooksContext.hooksOverrideSwitchPoint.hasBeenInvalidated()).toBe(true)
        release.countDown()
        worker.join(5000)
        expect(JvmHooksContext.hooksOverrideSwitchPoint.hasBeenInvalidated()).toBe(false)
        spMod.close()
    }

    it("testLongComparisonsAboveTwoPow53Precision") {
        val hooks = DynamoDefaultRuntimeHooks()
        val engine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            optimizationLevel = DynamoOptimizationLevel.O0
        )

        val fn = DynamoIrBuilder(
            id = "long64Compare",
            name = "long64Compare",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I64),
                DynamoParamDecl("b", DynamoType.I64),
                DynamoParamDecl("da", DynamoType.Dynamic),
                DynamoParamDecl("db", DynamoType.Dynamic)
            ),
            returnType = DynamoType.Bool
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val da = allocReg(DynamoType.Dynamic)
            val db = allocReg(DynamoType.Dynamic)
            val ltPrim = allocReg(DynamoType.Bool)
            val ltBoxed = allocReg(DynamoType.Dynamic)
            val lePrim = allocReg(DynamoType.Bool)
            val gtPrim = allocReg(DynamoType.Bool)
            val shipBoxed = allocReg(DynamoType.Dynamic)

            loadParam(a, 0)
            loadParam(b, 1)
            loadParam(da, 2)
            loadParam(db, 3)

            dynBinary(DynamoOpcode.DYN_LT, ltPrim, a, b)
            dynBinary(DynamoOpcode.DYN_LE, lePrim, a, b)
            dynBinary(DynamoOpcode.DYN_GT, gtPrim, b, a)
            dynBinary(DynamoOpcode.DYN_LT, ltBoxed, da, db)
            dynBinary(DynamoOpcode.DYN_SPACESHIP, shipBoxed, da, db)
            ret(ltPrim)
        }.build()

        val spaceshipFn = DynamoIrBuilder(
            id = "longSpaceship",
            name = "longSpaceship",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val res = allocReg(DynamoType.Dynamic)
            loadParam(a, 0)
            loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_SPACESHIP, res, a, b)
            ret(res)
        }.build()

        val mod = DynamoModule(
            name = "Long64PrecMod",
            packageName = "com.example.prec",
            functions = listOf(fn, spaceshipFn)
        )
        val compiled = engine.compileModule(mod, hooks)

        val p53 = 9007199254740992L // 2^53
        val p53Plus1 = 9007199254740993L // 2^53 + 1 (identical in Double!)
        expect(compiled.invokeFunction("long64Compare", arrayOf(p53, p53Plus1, p53, p53Plus1))).toBe(true)
        expect(compiled.invokeFunction("long64Compare", arrayOf(p53Plus1, p53, p53Plus1, p53))).toBe(false)
        expect(compiled.invokeFunction("long64Compare", arrayOf(Long.MAX_VALUE - 1L, Long.MAX_VALUE, Long.MAX_VALUE - 1L, Long.MAX_VALUE))).toBe(true)
        expect(compiled.invokeFunction("longSpaceship", arrayOf(p53, p53Plus1))).toBe(-1)
        expect(compiled.invokeFunction("longSpaceship", arrayOf(p53Plus1, p53))).toBe(1)
        expect(compiled.invokeFunction("longSpaceship", arrayOf(p53Plus1, p53Plus1))).toBe(0)
        expect(JvmDynamoBootstrapMethods.fastLongCompare(DynamoOpcode.DYN_LT, p53, p53Plus1)).toBe(true)
        expect(JvmDynamoBootstrapMethods.fastLongCompare(DynamoOpcode.DYN_GT, p53Plus1, p53)).toBe(true)
        compiled.close()
    }

    it("testWasmCustomCallDirectAndFieldAccessibility") {
        val hooks = object : DynamoDefaultRuntimeHooks() {
            var hostDirectCalls = 0
            override fun callDirect(functionName: String, args: Array<Any?>): Any? {
                hostDirectCalls++
                return super.callDirect(functionName, args)
            }
        }
        val engine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            optimizationLevel = DynamoOptimizationLevel.O0
        )

        val wasmCustomFn = DynamoIrBuilder(
            id = "wasm_custom",
            name = "wasm_custom",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val x = allocReg(DynamoType.I64)
            val delta = allocReg(DynamoType.I64)
            val res = allocReg(DynamoType.I64)
            loadParam(x, 0)
            constI64(delta, 100L)
            addI64(res, x, delta)
            ret(res)
        }.build()

        val callerFn = DynamoIrBuilder(
            id = "callWasmViaRuntime",
            name = "callWasmViaRuntime",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val x = allocReg(DynamoType.Dynamic)
            val out = allocReg(DynamoType.Dynamic)
            loadParam(x, 0)
            // Force runtime JvmDynamoRuntimeSupport.callDirect via unmatched symbol? Wait:
            // Call wasm_custom directly AND via JvmDynamoRuntimeSupport.callDirect directly:
            callDirect(out, "wasm_custom", intArrayOf(x))
            ret(out)
        }.build()

        val mod = DynamoModule(
            name = "WasmDirectMod",
            packageName = "com.example.wasm",
            functions = listOf(wasmCustomFn, callerFn)
        )
        val compiled = engine.compileModule(mod, hooks)
        expect(compiled.invokeFunction("callWasmViaRuntime", arrayOf(7L))).toBe(107L)

        val callerClass = compiled.loadedClasses.values.first()
        expect(JvmDynamoRuntimeSupport.callDirect(callerClass, hooks, "wasm_custom", arrayOf(23L))).toBe(123L)
        expect(hooks.hostDirectCalls).toBe(0)

        val bean = RestrictedFieldBean()
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, bean, "publicValue")).toBe(10L)
        // Non-opened JDK module/package private field (java.base/java.time) fails trySetAccessible() gracefully and falls back to hooks.getProperty
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, java.time.LocalDate.of(2026, 1, 1), "year")).toBeNull()
        compiled.close()
    }

    it("testIntrinsicRegistryCacheKeySeparationAndO0CustomPasses") {
        val hooks = DynamoDefaultRuntimeHooks()
        val sharedCache = JvmBytecodeCache()

        val fn = DynamoIrBuilder(
            id = "intrinsicCaller",
            name = "intrinsicCaller",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val arg = allocReg(DynamoType.I64)
            val res = allocReg(DynamoType.I64)
            constI64(arg, 5L)
            callDirect(res, "custom.double", intArrayOf(arg))
            ret(res)
        }.build()

        val mod = DynamoModule(
            name = "IntrinsicCacheMod",
            packageName = "com.example.intrinsic",
            functions = listOf(fn)
        )

        val regA = DynamoPureIntrinsicRegistry.DEFAULT.withIntrinsic("custom.double", isPure = true) { _, args ->
            val v = (args[0] as Number).toLong()
            DynamoConstantEvalResult.Value(v * 2L)
        }
        val regB = DynamoPureIntrinsicRegistry.DEFAULT.withIntrinsic("custom.double", isPure = true) { _, args ->
            val v = (args[0] as Number).toLong()
            DynamoConstantEvalResult.Value(v * 3L)
        }

        val engineA = JvmDynamoEngine(bytecodeCache = sharedCache, intrinsicRegistry = regA)
        val engineB = JvmDynamoEngine(bytecodeCache = sharedCache, intrinsicRegistry = regB)

        val modA = engineA.compileModule(mod, hooks)
        val modB = engineB.compileModule(mod, hooks)
        expect(modA.cacheKey).not.toBe(modB.cacheKey)
        expect(modB.cacheHit).toBe(false)
        expect(modA.invokeFunction("intrinsicCaller")).toBe(10L)
        expect(modB.invokeFunction("intrinsicCaller")).toBe(15L)

        // O0 must still execute customPasses!
        var customPassRan = false
        val customPass = object : DynamoIrOptimizationPass {
            override val id: String = "o0-custom-pass"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.PRE_SIMPLIFY
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                customPassRan = true
                return module
            }
        }
        val o0Engine = JvmDynamoEngine(
            optimizationLevel = DynamoOptimizationLevel.O0,
            customPasses = listOf(customPass)
        )
        val o0Mod = o0Engine.compileModule(mod, hooks)
        expect(customPassRan).toBe(true)

        modA.close()
        modB.close()
        o0Mod.close()
    }

    it("testEmittedDynamoShapeObjectAndModuleLifecycleAndBounds") {
        val hooks = DynamoDefaultRuntimeHooks()
        val engine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE)
        )

        val baseCtor = DynamoIrBuilder("BaseEntity.<init>", "<init>", returnType = DynamoType.Void).apply {
            createBlock("entry"); retVoid()
        }.build()
        val baseClass = DynamoClassDecl(
            name = "BaseEntity",
            packageName = "com.example.shape",
            fields = listOf(
                DynamoFieldDecl("id", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 1L, hasExplicitInitializer = true),
                DynamoFieldDecl("secret", DynamoType.Str, DynamoVisibility.PRIVATE, initialValue = "init", hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(function = baseCtor))
        )

        val subCtor = DynamoIrBuilder("UserEntity.<init>", "<init>", returnType = DynamoType.Void).apply {
            createBlock("entry"); retVoid()
        }.build()
        val subMethod = DynamoIrBuilder("UserEntity.tag", "tag", returnType = DynamoType.Str).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.Str)
            constStr(r, "user")
            ret(r)
        }.build()
        val subClass = DynamoClassDecl(
            name = "UserEntity",
            packageName = "com.example.shape",
            superClass = "com.example.shape.BaseEntity",
            fields = listOf(
                DynamoFieldDecl("active", DynamoType.Bool, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("tiny", DynamoType.I8, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("ubyte", DynamoType.U8, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("shortVal", DynamoType.I16, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("intVal", DynamoType.I32, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("floatVal", DynamoType.F32, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("score", DynamoType.F64, DynamoVisibility.PUBLIC),
                DynamoFieldDecl("optCount", DynamoType.Nullable(DynamoType.I64), DynamoVisibility.PUBLIC),
                DynamoFieldDecl("roCode", DynamoType.I32, DynamoVisibility.PUBLIC, setOf(DynamoModifier.READONLY), initialValue = 42, hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(function = subCtor)),
            methods = listOf(DynamoMethodDecl(name = "tag", function = subMethod))
        )

        val mod = DynamoModule(
            name = "ShapeContractMod",
            packageName = "com.example.shape",
            classes = listOf(baseClass, subClass)
        )
        val compiled = engine.compileModule(mod, hooks)

        val baseJavaClass = compiled.loadedClasses.getValue("com.example.shape.BaseEntity")
        val subJavaClass = compiled.loadedClasses.getValue("com.example.shape.UserEntity")
        expect(DynamoShapeObject::class.java.isAssignableFrom(baseJavaClass)).toBe(true)
        expect(DynamoShapeObject::class.java.isAssignableFrom(subJavaClass)).toBe(true)

        val baseInst = baseJavaClass.getConstructor().newInstance() as DynamoShapeObject
        val subInst = subJavaClass.getConstructor().newInstance() as DynamoShapeObject
        expect(baseInst.dynamoShapeId != 0).toBe(true)
        expect(subInst.dynamoShapeId != 0).toBe(true)
        expect(baseInst.dynamoShapeId != subInst.dynamoShapeId).toBe(true)

        val fieldNames = subJavaClass.getMethod("__dynamoFieldNames").invoke(subInst) as Array<*>
        expect(fieldNames.toList()).toEqual(
            listOf("id", "secret", "active", "tiny", "ubyte", "shortVal", "intVal", "floatVal", "score", "optCount", "roCode")
        )

        expect(subInst.resolveDynamoSlot("id")).toBe(0)
        expect(subInst.resolveDynamoSlot("secret")).toBe(1)
        expect(subInst.resolveDynamoSlot("active")).toBe(2)
        expect(subInst.resolveDynamoSlot("roCode")).toBe(10)
        expect(subInst.resolveDynamoSlot("missing")).toBe(-1)
        expect(subInst.readDynamoSlot(0)).toBe(1L)
        expect(subInst.readDynamoSlot(1)).toBe("init")
        expect(subInst.readDynamoSlot(10)).toBe(42)
        expect(subInst.readDynamoSlot(999)).toBeNull()

        subInst.writeDynamoSlot(1, "updated-secret")
        subInst.writeDynamoSlot(2, 1L)
        subInst.writeDynamoSlot(3, 7L)
        subInst.writeDynamoSlot(4, 300) // U8 masked to 0x2C (44)
        subInst.writeDynamoSlot(5, 12L)
        subInst.writeDynamoSlot(6, "55")
        subInst.writeDynamoSlot(7, 2.5)
        subInst.writeDynamoSlot(8, 9.75f)
        subInst.writeDynamoSlot(9, 123)
        expect(subInst.readDynamoSlot(1)).toBe("updated-secret")
        expect(subInst.readDynamoSlot(2)).toBe(true)
        expect(subInst.readDynamoSlot(3)).toBe(7.toByte())
        expect(subInst.readDynamoSlot(4)).toBe(44)
        expect(subInst.readDynamoSlot(5)).toBe(12.toShort())
        expect(subInst.readDynamoSlot(6)).toBe(55)
        expect(subInst.readDynamoSlot(7)).toBe(2.5f)
        expect(subInst.readDynamoSlot(8)).toBe(9.75)
        expect(subInst.readDynamoSlot(9)).toBe(123L)
        subInst.writeDynamoSlot(9, null)
        expect(subInst.readDynamoSlot(9)).toBeNull()

        expect { subInst.writeDynamoSlot(10, 99) }.toThrow(DynamoException::class)

        // Zero-reflection direct property access via JvmDynamoRuntimeSupport
        expect(JvmDynamoRuntimeSupport.getFieldOrProperty(hooks, subInst, "score")).toBe(9.75)
        JvmDynamoRuntimeSupport.setFieldOrProperty(hooks, subInst, "score", 11.5)
        expect(subInst.readDynamoSlot(8)).toBe(11.5)

        val mh = compiled.resolveDirectMethodHandle("UserEntity.tag")
        expect(mh).toBeNotNull()
        expect(mh!!.invoke(subInst)).toBe("user")

        // ThreadLocal cleanup on receiver & hooks (including exception path)
        expect {
            JvmHooksContext.withHooks(hooks) {
                JvmHooksContext.withReceiver(subInst) {
                    throw RuntimeException("boom")
                }
            }
        }.toThrow(RuntimeException::class)
        expect(JvmHooksContext.hasThreadLocalHookStack()).toBe(false)
        expect(JvmHooksContext.hasThreadLocalReceiverStack()).toBe(false)

        // Lazy loop back-edge hooks resolution using iinc
        val loopFn = DynamoIrBuilder(
            id = "pureLoop",
            name = "pureLoop",
            params = listOf(DynamoParamDecl("limit", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val header = createBlock("header")
            val body = createBlock("body")
            val exit = createBlock("exit")
            val limit = allocReg(DynamoType.I64)
            val idx = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val cond = allocReg(DynamoType.Bool)

            switchToBlock(entry)
            loadParam(limit, 0)
            constI64(idx, 0L)
            constI64(one, 1L)
            jump(header)

            switchToBlock(header)
            cmpI64(cond, idx, limit, DynamoCmpPredicate.LT)
            branchIfTrue(cond, body, exit)

            switchToBlock(body)
            addI64(idx, idx, one)
            jump(header)

            switchToBlock(exit)
            ret(idx)
        }.build()
        val loopHooks = OverridingTestHooks()
        val loopMod = engine.compileModule(
            DynamoModule(name = "PureLoopMod", packageName = "com.example.loop", functions = listOf(loopFn)),
            loopHooks
        )
        expect(loopMod.invokeFunction("pureLoop", arrayOf(300L))).toBe(300L)
        expect(loopHooks.backEdgeCalls.get()).toBe(1)
        loopMod.close()

        // Bounded caches
        val smallCache = JvmBytecodeCache(maxEntries = 2)
        smallCache.putClassBytes("a", emptyMap())
        smallCache.putClassBytes("b", emptyMap())
        smallCache.putClassBytes("c", emptyMap())
        expect(smallCache.size).toBe(2)

        val smallJavaCache = JvmJavaSourceCompiler(maxEntries = 2)
        smallJavaCache.compile(mapOf("com.example.b.B1" to "package com.example.b; public class B1 {}"))
        smallJavaCache.compile(mapOf("com.example.b.B2" to "package com.example.b; public class B2 {}"))
        smallJavaCache.compile(mapOf("com.example.b.B3" to "package com.example.b; public class B3 {}"))
        expect(smallJavaCache.cacheSize).toBe(2)

        // Close semantics: classBytes released, post-close invoke throws DynamoException
        expect(compiled.classBytes.isNotEmpty()).toBe(true)
        val tagFn = compiled.getFunction("UserEntity.tag")!!
        compiled.close()
        expect(compiled.isClosed).toBe(true)
        expect(compiled.classBytes.isEmpty()).toBe(true)
        expect(compiled.getFunction("UserEntity.tag")).toBeNull()
        expect(compiled.resolveDirectMethodHandle("UserEntity.tag")).toBeNull()
        expect { compiled.invokeFunction("UserEntity.tag") }.toThrow(DynamoException::class)
        expect { compiled.executeTopLevelInit() }.toThrow(DynamoException::class)
        expect { tagFn.invoke(receiver = subInst) }.toThrow(DynamoException::class)
    }
}
