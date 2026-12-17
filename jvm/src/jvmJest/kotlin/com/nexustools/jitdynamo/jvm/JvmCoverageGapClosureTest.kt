package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.ref.WeakReference

private class GapDynamicShape(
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

private class GapTrackingHooks : DynamoDefaultRuntimeHooks() {
    var getPropCalls = 0
    var setPropCalls = 0
    var callMethodCalls = 0
    var newInstanceCalls = 0

    override fun getProperty(target: Any?, name: String): Any? {
        getPropCalls++
        return "hook:$name"
    }

    override fun setProperty(target: Any?, name: String, value: Any?) {
        setPropCalls++
        super.setProperty(target, name, value)
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        callMethodCalls++
        return "method:$methodName:${args.size}"
    }

    override fun newInstance(className: String, args: Array<Any?>): Any {
        newInstanceCalls++
        return "fallback:$className:${args.size}"
    }
}

private class GapThrowingCtorBean {
    @Suppress("UNUSED_PARAMETER")
    constructor(x: Int) {
        throw IllegalStateException("ctor-boom-$x")
    }
}

@JestSuite
val jvmCoverageGapClosureSuite = jestSuite("JvmCoverageGapClosureTest") {
    fun strictO0Engine(): JvmDynamoEngine = JvmDynamoEngine(
        policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
        optimizationLevel = DynamoOptimizationLevel.O0
    )

    it("testBytecodeCacheJavaCompilerCompiledModuleClassLoaderAndGeneratorEdgeCases") {
        // JvmBytecodeCache: sha256Hex, zero-capacity, negative validation, evict miss, rich module key
        expect(JvmBytecodeCache.sha256Hex("abc".toByteArray())).toBe(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        )
        expect { JvmBytecodeCache(maxEntries = -1) }.toThrow(IllegalArgumentException::class)
        val zeroCache = JvmBytecodeCache(maxEntries = 0)
        zeroCache.putClassBytes("k", mapOf("A" to byteArrayOf(1)))
        expect(zeroCache.size).toBe(0)
        expect(zeroCache.getClassBytes("k")).toBeNull()
        expect(zeroCache.evict("missing")).toBe(false)

        val richModule = DynamoModule(
            name = "RichKeyMod",
            packageName = "com.example.rich",
            interfaces = listOf(
                DynamoInterfaceDecl(
                    name = "IRich",
                    packageName = "com.example.rich",
                    properties = listOf(DynamoFieldDecl("prop", DynamoType.I64))
                )
            ),
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "NsRich",
                    properties = listOf(DynamoFieldDecl("nsProp", DynamoType.Str))
                )
            ),
            compiledRegexPool = listOf(
                DynamoRegexDescriptor(
                    pattern = "(?<word>\\w+)",
                    flags = "i",
                    dialect = DynamoRegexDialect.PCRE,
                    delimiter = '/',
                    namedGroups = mapOf("word" to 1, "extra" to 2)
                )
            ),
            formatTemplatePool = listOf(
                DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d", listOf("%s", ":", "%d"))
            ),
            byteBlobs = listOf(byteArrayOf(1, 2, 3)),
            precompiledArtifactPool = listOf(
                DynamoPrecompiledArtifactDescriptor("lut", "k1", mapOf("a" to 1), byteArrayOf(9))
            )
        )
        val keyCache = JvmBytecodeCache()
        val k1 = keyCache.computeModuleKey(richModule)
        val k2 = keyCache.computeModuleKey(richModule.copy(compiledRegexPool = emptyList()))
        expect(k1 != k2).toBe(true)

        // JvmJavaSourceCompiler: invalid maxEntries, empty sources, explicit -classpath option, zero cache, clearCache
        expect { JvmJavaSourceCompiler(maxEntries = -1) }.toThrow(IllegalArgumentException::class)
        val javac = JvmJavaSourceCompiler(maxEntries = 0)
        expect { javac.compile(emptyMap()) }.toThrow(IllegalArgumentException::class)
        val compiledMap = javac.compile(
            sources = mapOf("com.example.jc.ExplicitCp" to "package com.example.jc; public class ExplicitCp { public static int v() { return 19; } }"),
            options = listOf("-classpath", System.getProperty("java.class.path") ?: ".")
        )
        expect(compiledMap.containsKey("com.example.jc.ExplicitCp")).toBe(true)
        expect(javac.cacheSize).toBe(0)
        javac.clearCache()

        // DynamoClassLoader: open resource stream, close idempotency, closed findClass & defineAll
        val cl = DynamoClassLoader()
        val loaded = cl.defineAll(compiledMap)
        expect(loaded.getValue("com.example.jc.ExplicitCp").getMethod("v").invoke(null)).toBe(19)
        cl.getResourceAsStream("com/example/jc/ExplicitCp.class").use { stream ->
            expect(stream).toBeNotNull()
        }
        expect(cl.getResourceAsStream("nonexistent/resource.txt")).toBeNull()
        cl.close()
        cl.close()
        expect(cl.getResourceAsStream("com/example/jc/ExplicitCp.class")).toBeNull()
        expect { cl.defineAll(compiledMap) }.toThrow(IllegalStateException::class)
        expect {
            val findMethod = DynamoClassLoader::class.java.getDeclaredMethod("findClass", String::class.java)
            findMethod.isAccessible = true
            try {
                findMethod.invoke(cl, "com.example.jc.ExplicitCp")
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        }.toThrow(ClassNotFoundException::class)

        // JvmCompiledModule defaults, functions property, missing function, JvmCompiledFunction invokeWithCaptures closed
        val hooks = DynamoDefaultRuntimeHooks()
        val simpleFn = DynamoIrBuilder("simple", "simple", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 7L)
            ret(r)
        }.build()
        val simpleMod = DynamoModule(name = "SimpleCompiledMod", packageName = "com.example.sc", functions = listOf(simpleFn))
        val compiledMod = strictO0Engine().compileModule(simpleMod, hooks)
        expect(compiledMod.functions.containsKey("simple")).toBe(true)
        expect(compiledMod.getFunction("noSuchFn")).toBeNull()
        expect { compiledMod.invokeFunction("noSuchFn") }.toThrow(NoSuchElementException::class)

        val directCompiledModule = JvmCompiledModule(
            declaration = simpleMod,
            tier = DynamoExecutionTier.JVM_BYTECODE,
            functions = compiledMod.functions,
            classBytes = compiledMod.classBytes,
            classLoader = compiledMod.classLoader,
            loadedClasses = compiledMod.loadedClasses,
            cacheHit = false
        )
        expect(directCompiledModule.cacheKey).toBeNull()
        expect(directCompiledModule.executeTopLevelInit()).toBe(Unit)

        val jvmFn = compiledMod.getFunction("simple") as JvmCompiledFunction
        compiledMod.close()
        expect { jvmFn.invokeWithCaptures(emptyArray(), null, emptyArray()) }.toThrow(DynamoException::class)

        // JvmGenerator: hasNext() caches lookahead, then step() consumes lookahead
        val genFn = DynamoIrBuilder("genTwo", "genTwo", returnType = DynamoType.Dynamic, isGenerator = true).apply {
            createBlock("entry")
            val v1 = allocReg(DynamoType.I64)
            val v2 = allocReg(DynamoType.I64)
            val sent = allocReg(DynamoType.Dynamic)
            constI64(v1, 11L)
            yieldValue(sent, v1)
            constI64(v2, 22L)
            ret(v2)
        }.build()
        val genMod = strictO0Engine().compileModule(
            DynamoModule(name = "GenLookaheadMod", packageName = "com.example.genla", functions = listOf(genFn)),
            hooks
        )
        val gen = genMod.invokeFunction("genTwo") as JvmGenerator
        expect(gen.hasNext()).toBe(true)
        val step1 = gen.step()
        expect(step1.done).toBe(false)
        expect(step1.value).toBe(11L)
        expect(gen.hasNext()).toBe(false)
        expect(gen.finalValue).toBe(22L)
        expect { gen.next() }.toThrow(NoSuchElementException::class)
        genMod.close()
    }

    it("testJvmJavacOverloadsNestedTypesInternalVisibilityEmptyModuleAndAsyncFailure") {
        val hooks = DynamoDefaultRuntimeHooks()
        val javacEngine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_JAVAC),
            optimizationLevel = DynamoOptimizationLevel.O0
        )

        // 1. Empty module -> JavaSourceEmitter returns emptyMap()
        val emptyCompiled = javacEngine.compileModule(
            DynamoModule(name = "EmptyJavacMod", packageName = "com.example.jempty"),
            hooks
        )
        expect(emptyCompiled.loadedClasses.isEmpty()).toBe(true)
        emptyCompiled.close()

        // 2. Module with internal visibility class (triggers privateLookupIn in bindJavacHooks),
        //    overloaded methods (candidates.size > 1), nested class, enum static method, namespace enum+class,
        //    and async function that throws -> ExecutionException unwrapped in JvmCompiledFunction
        val nestedMethod = DynamoIrBuilder("NestedInner.ping", "ping", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 33L); ret(r)
        }.build()
        val nestedCls = DynamoClassDecl(
            name = "NestedInner",
            packageName = "com.example.jrich",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("NestedInner.<init>", "<init>", returnType = DynamoType.Void).apply {
                        createBlock("entry"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(DynamoMethodDecl("ping", function = nestedMethod))
        )
        val overloadLong = DynamoIrBuilder(
            "OverloadBox.calcLong",
            "calc",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry"); val x = allocReg(DynamoType.I64); loadParam(x, 0); ret(x)
        }.build()
        val overloadStr = DynamoIrBuilder(
            "OverloadBox.calcStr",
            "calc",
            params = listOf(DynamoParamDecl("s", DynamoType.Str)),
            returnType = DynamoType.Str
        ).apply {
            createBlock("entry"); val s = allocReg(DynamoType.Str); loadParam(s, 0); ret(s)
        }.build()
        val dynMethod = DynamoIrBuilder(
            "OverloadBox.useDyn",
            "useDyn",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.Dynamic)
            val b = allocReg(DynamoType.Dynamic)
            val out = allocReg(DynamoType.Dynamic)
            loadParam(a, 0); loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_ADD, out, a, b)
            ret(out)
        }.build()

        val internalOverloadBox = DynamoClassDecl(
            name = "OverloadBox",
            packageName = "com.example.jrich",
            visibility = DynamoVisibility.INTERNAL,
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("OverloadBox.<init>", "<init>", returnType = DynamoType.Void).apply {
                        createBlock("entry"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl("calc", function = overloadLong),
                DynamoMethodDecl("calc", function = overloadStr),
                DynamoMethodDecl("useDyn", function = dynMethod)
            ),
            nestedClasses = listOf(nestedCls)
        )

        val enumWithStatic = DynamoEnumDecl(
            name = "RichEnum",
            packageName = "com.example.jrich",
            entries = listOf(DynamoEnumEntryDecl("ONE")),
            staticMethods = listOf(
                DynamoMethodDecl(
                    name = "code",
                    modifiers = setOf(DynamoModifier.STATIC),
                    function = DynamoIrBuilder("RichEnum.code", "code", returnType = DynamoType.I64).apply {
                        createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 99L); ret(r)
                    }.build()
                )
            )
        )

        val nsEnum = DynamoEnumDecl(
            name = "NsMode",
            packageName = "com.example.jrich",
            entries = listOf(DynamoEnumEntryDecl("A"))
        )
        val nsCls = DynamoClassDecl(
            name = "NsBox",
            packageName = "com.example.jrich",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("NsBox.<init>", "<init>", returnType = DynamoType.Void).apply {
                        createBlock("entry"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "valFn",
                    function = DynamoIrBuilder("NsBox.valFn", "valFn", returnType = DynamoType.I64).apply {
                        createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 55L); ret(r)
                    }.build()
                )
            )
        )
        val nsDecl = DynamoNamespaceDecl(name = "SubNs", enums = listOf(nsEnum), classes = listOf(nsCls))

        val asyncBoomFn = DynamoIrBuilder(
            id = "asyncBoom",
            name = "asyncBoom",
            returnType = DynamoType.I64,
            isAsync = true
        ).apply {
            createBlock("entry")
            val msg = allocReg(DynamoType.Str)
            constStr(msg, "async-failure")
            throwEx(msg)
        }.build()

        val richMod = DynamoModule(
            name = "RichJavacMod",
            packageName = "com.example.jrich",
            classes = listOf(internalOverloadBox),
            enums = listOf(enumWithStatic),
            namespaces = listOf(nsDecl),
            functions = listOf(asyncBoomFn)
        )
        val compiled = javacEngine.compileModule(richMod, hooks)
        expect(compiled.invokeFunction("RichEnum.code")).toBe(99L)
        val boxCls = compiled.loadedClasses.getValue("com.example.jrich.OverloadBox")
        val boxCtor = boxCls.getDeclaredConstructor().apply { isAccessible = true }
        val boxInst = boxCtor.newInstance()
        expect(compiled.invokeFunction("OverloadBox.calcLong", arrayOf(12L), receiver = boxInst)).toBe(12L)
        expect(compiled.invokeFunction("OverloadBox.calcStr", arrayOf("ok"), receiver = boxInst)).toBe("ok")
        expect(compiled.invokeFunction("OverloadBox.useDyn", arrayOf(4L, 5L), receiver = boxInst)).toBe(9L)
        expect { compiled.invokeFunction("asyncBoom") }.toThrow(DynamoException::class)
        compiled.close()
    }

    it("testIntrinsicFingerprintFullAstWalkAndDefineAllFailureCleanup") {
        val hooks = DynamoDefaultRuntimeHooks()
        val reg = DynamoPureIntrinsicRegistry.DEFAULT
            .withIntrinsic("custom.pureOnly", isPure = true) { _, _ -> DynamoConstantEvalResult.Leave }
            .withIntrinsic("custom.evalOnly", isPure = false) { _, args ->
                DynamoConstantEvalResult.Value((args[0] as Number).toLong() + 1L)
            }

        val pureFn = DynamoIrBuilder("pureFn", "pureFn", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val r = allocReg(DynamoType.I64)
            constI64(a, 1L)
            callDirect(r, "custom.pureOnly", intArrayOf(a))
            ret(a)
        }.build()
        val nestedFn = DynamoIrBuilder("nestedFn", "nestedFn", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val r = allocReg(DynamoType.I64)
            constI64(a, 2L)
            callDirect(r, "custom.evalOnly", intArrayOf(a))
            ret(a)
        }.build()
        val topFn = pureFn.copy(nestedFunctions = listOf(nestedFn))
        val initFn = DynamoIrBuilder("initFn", "initFn", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 0L); ret(r)
        }.build()

        val innerCls = DynamoClassDecl(
            name = "InnerCls",
            packageName = "com.example.fp",
            constructors = listOf(DynamoConstructorDecl(function = initFn.copy(id = "ic.<init>", name = "<init>", returnType = DynamoType.Void, blocks = initFn.blocks.map { it.copy(instructions = listOf(com.nexustools.jitdynamo.ir.DynamoInstruction(DynamoOpcode.RETURN_VOID))) }))),
            methods = listOf(DynamoMethodDecl("m", function = pureFn.copy(id = "ic.m"))),
            staticMethods = listOf(DynamoMethodDecl("sm", modifiers = setOf(DynamoModifier.STATIC), function = pureFn.copy(id = "ic.sm")))
        )
        val outerCls = DynamoClassDecl(
            name = "OuterCls",
            packageName = "com.example.fp",
            nestedClasses = listOf(innerCls),
            methods = listOf(DynamoMethodDecl("om", function = pureFn.copy(id = "oc.om"))),
            staticMethods = listOf(DynamoMethodDecl("osm", modifiers = setOf(DynamoModifier.STATIC), function = pureFn.copy(id = "oc.osm")))
        )
        val fpEnum = DynamoEnumDecl(
            name = "FpEnum",
            packageName = "com.example.fp",
            entries = listOf(DynamoEnumEntryDecl("E")),
            methods = listOf(DynamoMethodDecl("em", function = pureFn.copy(id = "en.em"))),
            staticMethods = listOf(DynamoMethodDecl("esm", modifiers = setOf(DynamoModifier.STATIC), function = pureFn.copy(id = "en.esm")))
        )
        val subNs = DynamoNamespaceDecl(
            name = "DeepNs",
            functions = listOf(pureFn.copy(id = "deep.fn")),
            classes = listOf(outerCls.copy(name = "DeepCls", methods = emptyList(), staticMethods = emptyList(), nestedClasses = emptyList())),
            enums = listOf(fpEnum.copy(name = "DeepEnum", methods = emptyList(), staticMethods = emptyList()))
        )
        val rootNs = DynamoNamespaceDecl(name = "RootNs", namespaces = listOf(subNs))

        val fpMod = DynamoModule(
            name = "FpMod",
            packageName = "com.example.fp",
            topLevelInit = initFn,
            functions = listOf(topFn),
            classes = listOf(outerCls),
            enums = listOf(fpEnum),
            namespaces = listOf(rootNs)
        )
        val fpEngine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            optimizationLevel = DynamoOptimizationLevel.O0,
            intrinsicRegistry = reg
        )
        val fpCompiled = fpEngine.compileModule(fpMod, hooks)
        expect(fpCompiled.cacheKey).toBeNotNull()
        fpCompiled.close()

        // Broken superclass triggers defineAll NoClassDefFoundError cleanup in compileModule (both bytecode and javac)
        val brokenMod = DynamoModule(
            name = "BrokenSuperMod",
            packageName = "com.example.broken",
            classes = listOf(
                DynamoClassDecl(
                    name = "BrokenChild",
                    packageName = "com.example.broken",
                    superClass = "com.example.missing.NoSuchParent"
                )
            )
        )
        expect { strictO0Engine().compileModule(brokenMod, hooks) }.toThrow(Throwable::class)
    }

    it("testHooksContextAndRuntimeSupportFallbacksDefaultArgsAndCacheEviction") {
        // JvmHooksContext: popHooks when empty, unregisterClassLoader(null), ClassValue stale-null refresh, resolveHooks fallback
        JvmHooksContext.popHooks()
        JvmHooksContext.unregisterClassLoader(null)

        val dummyLoader = DynamoClassLoader()
        val dummyBytes = JvmJavaSourceCompiler().compile(
            mapOf("com.example.ctx.CtxTarget" to "package com.example.ctx; public class CtxTarget { private static int privStatic() { return 42; } private int privInst() { return 84; } }")
        )
        val dummyCls = dummyLoader.defineAll(dummyBytes).getValue("com.example.ctx.CtxTarget")

        // First query populates ClassValue with null, then registerClassLoaderContext -> second query invalidates & returns live!
        expect(JvmHooksContext.getModuleContext(dummyCls)).toBeNull()
        val hooks = GapTrackingHooks()
        val fnWithDefaults = DynamoIrBuilder(
            id = "defaultsFn",
            name = "defaultsFn",
            params = listOf(
                DynamoParamDecl("b", DynamoType.Bool),
                DynamoParamDecl("i8", DynamoType.I8),
                DynamoParamDecl("u8", DynamoType.U8),
                DynamoParamDecl("i16", DynamoType.I16),
                DynamoParamDecl("i32", DynamoType.I32),
                DynamoParamDecl("i64", DynamoType.I64),
                DynamoParamDecl("f32", DynamoType.F32),
                DynamoParamDecl("f64", DynamoType.F64),
                DynamoParamDecl("s", DynamoType.Nullable(DynamoType.Str))
            ),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val b = allocReg(DynamoType.Bool)
            val i8 = allocReg(DynamoType.I8)
            val u8 = allocReg(DynamoType.U8)
            val i16 = allocReg(DynamoType.I16)
            val i32 = allocReg(DynamoType.I32)
            val i64 = allocReg(DynamoType.I64)
            val f32 = allocReg(DynamoType.F32)
            val f64 = allocReg(DynamoType.F64)
            val s = allocReg(DynamoType.Nullable(DynamoType.Str))
            val out = allocReg(DynamoType.I64)
            loadParam(b, 0); loadParam(i8, 1); loadParam(u8, 2); loadParam(i16, 3)
            loadParam(i32, 4); loadParam(i64, 5); loadParam(f32, 6); loadParam(f64, 7); loadParam(s, 8)
            addI64(out, i64, i64)
            ret(out)
        }.build()

        val mod = strictO0Engine().compileModule(
            DynamoModule(name = "DefaultsMod", packageName = "com.example.defs", functions = listOf(fnWithDefaults)),
            hooks
        )
        // Call with 0 args -> invokes defaultForType() for all 9 parameter types!
        expect(mod.invokeFunction("defaultsFn", emptyArray())).toBe(0L)

        // Bind dummyCls into a ModuleContext and verify ClassValue refresh + resolveHooks(callerClass, staleRef)
        val dummyCtx = JvmHooksContext.ModuleContext(
            module = DynamoModule("Dummy", "com.example.ctx"),
            hooks = hooks,
            classLoader = dummyLoader,
            functionsById = emptyMap(),
            functionsByName = emptyMap()
        )
        JvmHooksContext.registerClassLoaderContext(dummyLoader, dummyCtx)
        expect(JvmHooksContext.getModuleContext(dummyCls) === dummyCtx).toBe(true)

        val closedLoader = DynamoClassLoader().apply { close() }
        val staleCtx = JvmHooksContext.ModuleContext(
            module = DynamoModule("Stale", "com.example.stale"),
            hooks = hooks,
            classLoader = closedLoader,
            functionsById = emptyMap(),
            functionsByName = emptyMap()
        )
        staleCtx.clear()
        expect(JvmHooksContext.resolveHooks(dummyCls, null) === hooks).toBe(true)
        expect(JvmHooksContext.resolveHooks(dummyCls, WeakReference(staleCtx)) === hooks).toBe(true)

        // resolveMethodHandle privateLookupIn fallback for private static and private virtual methods
        val privStaticBinding = JvmHooksContext.FunctionBinding(
            declaration = fnWithDefaults.copy(id = "ps", name = "privStatic", params = emptyList(), returnType = DynamoType.I32),
            ownerBinaryName = "com.example.ctx.CtxTarget",
            jvmMethodName = "privStatic",
            descriptor = "()I",
            isStatic = true,
            icSlots = emptyList()
        )
        val privInstBinding = JvmHooksContext.FunctionBinding(
            declaration = fnWithDefaults.copy(id = "pi", name = "privInst", params = emptyList(), returnType = DynamoType.I32),
            ownerBinaryName = "com.example.ctx.CtxTarget",
            jvmMethodName = "privInst",
            descriptor = "()I",
            isStatic = false,
            icSlots = emptyList()
        )
        val staticMh = JvmDynamoRuntimeSupport.resolveMethodHandle(privStaticBinding, dummyCtx)
        val instMh = JvmDynamoRuntimeSupport.resolveMethodHandle(privInstBinding, dummyCtx)
        val instObj = dummyCls.getConstructor().newInstance()
        expect(staticMh.invoke()).toBe(42)
        expect(instMh.invoke(instObj)).toBe(84)

        // resolveMethodHandle closed module throws DynamoException
        expect { JvmDynamoRuntimeSupport.resolveMethodHandle(privStaticBinding, staleCtx) }.toThrow(DynamoException::class)

        // Unbound callerClass failures in JvmDynamoRuntimeSupport
        val unboundCls = GapTrackingHooks::class.java
        expect { JvmDynamoRuntimeSupport.makeClosure(unboundCls, hooks, "x", emptyArray()) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.makeClosure(dummyCls, hooks, "missingFn", emptyArray()) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.loadPrecompiledRegex(unboundCls, "x", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.loadPrecompiledRegex(dummyCls, "missing", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.loadFormatTemplate(unboundCls, "x", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.loadFormatTemplate(dummyCls, "missing", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.loadPrecompiledObject(unboundCls, "x", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.loadPrecompiledObject(dummyCls, "missing", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.copyByteBlob(unboundCls, "x", 0) }.toThrow(DynamoException::class)
        expect { JvmDynamoRuntimeSupport.copyByteBlob(dummyCls, "missing", 0) }.toThrow(DynamoException::class)

        // newInstance: 0 matching constructors -> hooks.newInstance; throwing constructor -> targetException unwrapped
        expect(
            JvmDynamoRuntimeSupport.newInstance(dummyCls, hooks, GapThrowingCtorBean::class.java.name, arrayOf(1, 2))
        ).toBe("fallback:${GapThrowingCtorBean::class.java.name}:2")
        expect(hooks.newInstanceCalls).toBe(1)
        expect {
            JvmDynamoRuntimeSupport.newInstance(dummyCls, hooks, GapThrowingCtorBean::class.java.name, arrayOf(9))
        }.toThrow(IllegalStateException::class)

        // deserializeType unknown tag -> Dynamic, and parseTypeSpecCached > 4096 eviction
        expect(JvmDynamoRuntimeSupport.deserializeType("Q")).toBe(DynamoType.Dynamic)
        for (i in 0 until 4150) {
            val spec = JvmDynamoRuntimeSupport.serializeType(DynamoType.Ref("com.example.evict.Type$i"))
            JvmDynamoRuntimeSupport.matchesGuardType(hooks, Any(), spec)
        }

        // dexCompatible IC paths with dynamoShapeId == -1, unresolved slots (-1), null method slot, and trackIcHitStats
        val dexFn = DynamoIrBuilder(
            id = "dexIcFn",
            name = "dexIcFn",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic), DynamoParamDecl("v", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val obj = allocReg(DynamoType.Dynamic)
            val v = allocReg(DynamoType.Dynamic)
            val g = allocReg(DynamoType.Dynamic)
            val m = allocReg(DynamoType.Dynamic)
            loadParam(obj, 0); loadParam(v, 1)
            setPropIc(obj, "p", v, allocIcSlot("s0"))
            getPropIc(g, obj, "p", allocIcSlot("g0"))
            callMethodIc(m, obj, "m", intArrayOf(), allocIcSlot("c0"))
            ret(m)
        }.build()
        val dexEngine = JvmDynamoEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
            optimizationLevel = DynamoOptimizationLevel.O0,
            dexCompatible = true
        )
        val dexMod = dexEngine.compileModule(
            DynamoModule(name = "DexIcEdgeMod", packageName = "com.example.dexedge", functions = listOf(dexFn)),
            hooks
        )
        val noShape = GapDynamicShape(-1, mapOf("p" to 0, "m" to 1), arrayOf("v0", null))
        val unmappedShape = GapDynamicShape(5001, emptyMap(), emptyArray())
        val prevTrack = JvmHooksContext.trackIcHitStats
        JvmHooksContext.trackIcHitStats = true
        try {
            // 1. shapeId == -1 hits synchronized path and null method slot -> hooks.callMethod
            expect(dexMod.invokeFunction("dexIcFn", arrayOf(noShape, "updated"))).toBe("method:m:0")
            expect(noShape.readDynamoSlot(0)).toBe("updated")
            // 2. Second call with shapeId == -1 hits existing >= 0 inside synchronized(ic) with trackIcHitStats = true
            expect(dexMod.invokeFunction("dexIcFn", arrayOf(noShape, "again"))).toBe("method:m:0")
            // 3. Shape with resolveDynamoSlot == -1 falls back to hooks
            expect(dexMod.invokeFunction("dexIcFn", arrayOf(unmappedShape, "x"))).toBe("method:m:0")
            expect(hooks.getPropCalls > 0).toBe(true)
            expect(hooks.setPropCalls > 0).toBe(true)
            expect(hooks.callMethodCalls >= 3).toBe(true)
        } finally {
            JvmHooksContext.trackIcHitStats = prevTrack
        }

        dexMod.close()
        mod.close()
        dummyLoader.close()
    }

    it("testBootstrapMethodsErrorPathsFastGuardsAndRefHelpers") {
        val hooks = GapTrackingHooks()
        val fn = DynamoIrBuilder(
            id = "bsmTarget",
            name = "bsmTarget",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I64),
                DynamoParamDecl("b", DynamoType.I64),
                DynamoParamDecl("x", DynamoType.Dynamic),
                DynamoParamDecl("y", DynamoType.Dynamic),
                DynamoParamDecl("recv", DynamoType.Dynamic)
            ),
            returnType = DynamoType.F64
        ).apply {
            createBlock("entry")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val x = allocReg(DynamoType.Dynamic)
            val y = allocReg(DynamoType.Dynamic)
            val recv = allocReg(DynamoType.Dynamic)
            val powRes = allocReg(DynamoType.F64)
            val bitRes = allocReg(DynamoType.Dynamic)
            val dynMeth = allocReg(DynamoType.Dynamic)
            loadParam(a, 0); loadParam(b, 1); loadParam(x, 2); loadParam(y, 3); loadParam(recv, 4)
            dynBinary(DynamoOpcode.DYN_POW, powRes, a, b)
            dynBinary(DynamoOpcode.DYN_BIT_AND, bitRes, x, y)
            callMethodIc(dynMeth, recv, "run", intArrayOf(), allocIcSlot("cm0"))
            ret(powRes)
        }.build()

        val mod = strictO0Engine().compileModule(
            DynamoModule(name = "BsmGapMod", packageName = "com.example.bsmgap", functions = listOf(fn)),
            hooks
        )
        // Exercises DYN_POW with (JJ)D fast path AND DYN_BIT_AND with doubleSupported == false AND CallMethodPicSite
        val nullSlotShape = GapDynamicShape(7001, mapOf("run" to 0), arrayOf(null))
        val unmappedShape = GapDynamicShape(7002, emptyMap(), emptyArray())
        val prevTrack = JvmHooksContext.trackIcHitStats
        JvmHooksContext.trackIcHitStats = true
        try {
            // First call populates CallMethodPicSite for shape 7001 with null member -> hooks.callMethod
            expect(mod.invokeFunction("bsmTarget", arrayOf(2L, 3L, 15L, 7L, nullSlotShape))).toBe(8.0)
            // Second call hits fastCallMethod with member == null and trackIcHitStats = true!
            expect(mod.invokeFunction("bsmTarget", arrayOf(3L, 2L, 12L, 10L, nullSlotShape))).toBe(9.0)
            // Call with unmapped shape 7002 (resolveDynamoSlot == -1) -> hooks.callMethod
            expect(mod.invokeFunction("bsmTarget", arrayOf(2L, 4L, 9L, 3L, unmappedShape))).toBe(16.0)
        } finally {
            JvmHooksContext.trackIcHitStats = prevTrack
        }

        // Direct bootstrapDynOp error paths + unbound caller fast-path checks
        val lookup = MethodHandles.lookup()
        expect {
            JvmDynamoBootstrapMethods.bootstrapDynOp(
                lookup,
                "NO_SUCH_OP",
                MethodType.methodType(Any::class.java, Any::class.java, Any::class.java)
            )
        }.toThrow(DynamoException::class)
        expect {
            JvmDynamoBootstrapMethods.bootstrapDynOp(
                lookup,
                DynamoOpcode.ADD_I64.name,
                MethodType.methodType(Any::class.java, Any::class.java, Any::class.java)
            )
        }.toThrow(DynamoException::class)

        // Unbound callerClass withHooks active -> canUseDefaultBinaryFastPath / CompareFastPath via currentHooksOrNull()
        JvmHooksContext.withHooks(DynamoDefaultRuntimeHooks()) {
            val binCs = JvmDynamoBootstrapMethods.bootstrapDynOp(
                lookup,
                DynamoOpcode.DYN_ADD.name,
                MethodType.methodType(Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            )
            expect(binCs.dynamicInvoker().invoke(4L, 5L)).toBe(9L)
            val cmpCs = JvmDynamoBootstrapMethods.bootstrapDynOp(
                lookup,
                DynamoOpcode.DYN_LT.name,
                MethodType.methodType(Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            )
            expect(cmpCs.dynamicInvoker().invoke(4L, 5L)).toBe(true)
        }
        // Unbound callerClass without hooks -> returns false in canUseDefaultBinaryFastPath/CompareFastPath
        val slowBinCs = JvmDynamoBootstrapMethods.bootstrapDynOp(
            lookup,
            DynamoOpcode.DYN_ADD.name,
            MethodType.methodType(Any::class.java, Any::class.java, Any::class.java)
        )
        expect(slowBinCs.target).toBeNotNull()
        val slowCmpCs = JvmDynamoBootstrapMethods.bootstrapDynOp(
            lookup,
            DynamoOpcode.DYN_EQ.name,
            MethodType.methodType(Any::class.java, Any::class.java, Any::class.java)
        )
        expect(slowCmpCs.target).toBeNotNull()

        // Direct fast* error paths & Ref helpers
        expect(JvmDynamoBootstrapMethods.fastLongBinaryPrim(DynamoOpcode.DYN_POW, 2L, 3L)).toBe(8L)
        expect { JvmDynamoBootstrapMethods.fastLongBinaryPrim(DynamoOpcode.DYN_NOT, 1L, 1L) }.toThrow(DynamoException::class)
        expect(JvmDynamoBootstrapMethods.fastLongBinaryDouble(DynamoOpcode.DYN_POW, 2L, 3L)).toBe(8.0)
        expect { JvmDynamoBootstrapMethods.fastLongBinaryDouble(DynamoOpcode.DYN_ADD, 2L, 3L) }.toThrow(DynamoException::class)
        expect { JvmDynamoBootstrapMethods.fastDoubleBinaryPrim(DynamoOpcode.DYN_NOT, 1.0, 1.0) }.toThrow(DynamoException::class)
        expect { JvmDynamoBootstrapMethods.fastLongComparePrim(DynamoOpcode.DYN_ADD, 1L, 1L) }.toThrow(DynamoException::class)
        expect { JvmDynamoBootstrapMethods.fastDoubleComparePrim(DynamoOpcode.DYN_ADD, 1.0, 1.0) }.toThrow(DynamoException::class)

        val callerCls = mod.loadedClasses.values.first()
        val callerRef = WeakReference<Class<*>>(callerCls)
        expect(JvmDynamoBootstrapMethods.execDynBinaryRef(callerRef, DynamoOpcode.DYN_ADD, 10L, 5L)).toBe(15L)
        expect(JvmDynamoBootstrapMethods.execDynConcatRef(callerRef, "a", "b")).toBe("ab")
        expect(JvmDynamoBootstrapMethods.execDynCompareRef(callerRef, DynamoOpcode.DYN_LT, 1L, 2L)).toBe(true)
        expect(JvmDynamoBootstrapMethods.execDynUnaryRef(callerRef, DynamoOpcode.DYN_NEG, 7L)).toBe(-7L)
        expect(JvmDynamoBootstrapMethods.execDynToBoolRef(callerRef, 1L)).toBe(true)
        expect(JvmDynamoBootstrapMethods.execDynTypeOfRef(callerRef, "hi")).toBe("string")
        expect(JvmDynamoBootstrapMethods.execDynInstanceOfRef(callerRef, "hi", null, "String")).toBe(true)

        mod.close()
    }

    it("testShapeSynthesisExternalSuperclassCharNullableFieldsAndMethodCollisions") {
        val hooks = DynamoDefaultRuntimeHooks()
        val javac = JvmJavaSourceCompiler()
        val extSources = mapOf(
            "com.example.extshape.ExtSamePkgParent" to """
                package com.example.extshape;
                public class ExtSamePkgParent {
                    public static int IGNORED_STATIC = 99;
                    public char extChar = 'A';
                    int samePkgField = 12;
                    private int secretExt = 77;
                }
            """.trimIndent(),
            "com.example.otherpkg.ExtOtherPkgParent" to """
                package com.example.otherpkg;
                public class ExtOtherPkgParent {
                    protected long protLong = 55L;
                    int otherPkgPrivate = 88;
                }
            """.trimIndent(),
            "com.example.extshape.ExtAlreadyShape" to """
                package com.example.extshape;
                import com.nexustools.jitdynamo.spi.DynamoShapeObject;
                public class ExtAlreadyShape implements DynamoShapeObject {
                    public int getDynamoShapeId() { return 4242; }
                    public int resolveDynamoSlot(String name) { return -1; }
                    public Object readDynamoSlot(int slot) { return null; }
                    public void writeDynamoSlot(int slot, Object value) {}
                }
            """.trimIndent()
        )
        val extBytes = javac.compile(extSources)
        val parentCl = DynamoClassLoader()
        parentCl.defineAll(extBytes)

        // Subclass extending ExtSamePkgParent (char, same-pkg, private excluded, static excluded)
        val childSamePkg = DynamoClassDecl(
            name = "ChildSamePkg",
            packageName = "com.example.extshape",
            superClass = "com.example.extshape.ExtSamePkgParent",
            fields = listOf(
                DynamoFieldDecl("nStr", DynamoType.Nullable(DynamoType.Str)),
                DynamoFieldDecl("nBool", DynamoType.Nullable(DynamoType.Bool)),
                DynamoFieldDecl("nI8", DynamoType.Nullable(DynamoType.I8)),
                DynamoFieldDecl("nI16", DynamoType.Nullable(DynamoType.I16)),
                DynamoFieldDecl("nI32", DynamoType.Nullable(DynamoType.I32)),
                DynamoFieldDecl("nU8", DynamoType.Nullable(DynamoType.U8)),
                DynamoFieldDecl("nF32", DynamoType.Nullable(DynamoType.F32)),
                DynamoFieldDecl("nF64", DynamoType.Nullable(DynamoType.F64)),
                DynamoFieldDecl("dynVal", DynamoType.Dynamic),
                DynamoFieldDecl("arrVal", DynamoType.ArrayOf(DynamoType.I64)),
                DynamoFieldDecl("roStr", DynamoType.Str, modifiers = setOf(DynamoModifier.FINAL), initialValue = "fixed", hasExplicitInitializer = true)
            )
        )
        // Subclass extending ExtOtherPkgParent (protected field visible, package-private excluded)
        val childOtherPkg = DynamoClassDecl(
            name = "ChildOtherPkg",
            packageName = "com.example.extshape",
            superClass = "com.example.otherpkg.ExtOtherPkgParent"
        )
        // Subclass extending ExtAlreadyShape -> buildShapeSynthesisPlan returns null
        val childOfShape = DynamoClassDecl(
            name = "ChildOfExternalShape",
            packageName = "com.example.extshape",
            superClass = "com.example.extshape.ExtAlreadyShape"
        )
        // Interface extending DynamoShapeObject -> class implementing it keeps alreadyInheritsInterface = true
        val shapeIface = DynamoInterfaceDecl(
            name = "IShapeDerived",
            packageName = "com.example.extshape",
            superInterfaces = listOf("com.nexustools.jitdynamo.spi.DynamoShapeObject")
        )
        val implDerivedShape = DynamoClassDecl(
            name = "ImplDerivedShape",
            packageName = "com.example.extshape",
            interfaces = listOf("com.example.extshape.IShapeDerived")
        )
        // Class with colliding shape method + private field, and a subclass -> ancHasShape == false, isPrivateSuper skipped
        val collidingParent = DynamoClassDecl(
            name = "CollidingParent",
            packageName = "com.example.extshape",
            fields = listOf(DynamoFieldDecl("hiddenPriv", DynamoType.I64, DynamoVisibility.PRIVATE)),
            methods = listOf(
                DynamoMethodDecl(
                    name = "getDynamoShapeId",
                    function = DynamoIrBuilder("CollidingParent.getDynamoShapeId", "getDynamoShapeId", returnType = DynamoType.I32).apply {
                        createBlock("entry"); val r = allocReg(DynamoType.I32); constI32(r, 9); ret(r)
                    }.build()
                )
            )
        )
        val childOfColliding = DynamoClassDecl(
            name = "ChildOfColliding",
            packageName = "com.example.extshape",
            superClass = "com.example.extshape.CollidingParent",
            fields = listOf(DynamoFieldDecl("ownField", DynamoType.I64))
        )

        val mod = DynamoModule(
            name = "ExtShapeMod",
            packageName = "com.example.extshape",
            interfaces = listOf(shapeIface),
            classes = listOf(childSamePkg, childOtherPkg, childOfShape, implDerivedShape, collidingParent, childOfColliding)
        )
        val compiled = strictO0Engine().compileModule(mod, hooks, parentClassLoader = parentCl)

        val cls = compiled.loadedClasses.getValue("com.example.extshape.ChildSamePkg")
        val inst = cls.getConstructor().newInstance() as DynamoShapeObject
        expect(inst.resolveDynamoSlot("IGNORED_STATIC")).toBe(-1)
        expect(inst.resolveDynamoSlot("secretExt")).toBe(-1)
        val resolveMethod = cls.getMethod("resolveDynamoSlot", String::class.java)
        expect(resolveMethod.invoke(inst, null)).toBe(-1)

        val charSlot = inst.resolveDynamoSlot("extChar")
        expect(charSlot >= 0).toBe(true)
        expect(inst.readDynamoSlot(charSlot)).toBe('A')
        inst.writeDynamoSlot(charSlot, 'Z'.code)
        expect(inst.readDynamoSlot(charSlot)).toBe('Z')

        // Exercise writeDynamoSlot + readDynamoSlot on all nullable/Dynamic/ArrayOf/final-same-value fields
        fun testSlot(name: String, v: Any?, expected: Any?) {
            val s = inst.resolveDynamoSlot(name)
            inst.writeDynamoSlot(s, v)
            expect(inst.readDynamoSlot(s)).toBe(expected)
            inst.writeDynamoSlot(s, null)
            expect(inst.readDynamoSlot(s)).toBeNull()
        }
        testSlot("nStr", 123, "123")
        testSlot("nBool", 1L, true)
        testSlot("nI8", 9L, 9.toByte())
        testSlot("nI16", 17L, 17.toShort())
        testSlot("nI32", 42L, 42)
        testSlot("nU8", 260, 4)
        testSlot("nF32", 1.5, 1.5f)
        testSlot("nF64", 2.25f, 2.25)

        val dynSlot = inst.resolveDynamoSlot("dynVal")
        inst.writeDynamoSlot(dynSlot, "dyn-obj")
        expect(inst.readDynamoSlot(dynSlot)).toBe("dyn-obj")

        val arrSlot = inst.resolveDynamoSlot("arrVal")
        val arr = longArrayOf(10L, 20L)
        inst.writeDynamoSlot(arrSlot, arr)
        expect((inst.readDynamoSlot(arrSlot) as LongArray).toList()).toEqual(listOf(10L, 20L))

        // Writing identical value to final field must succeed without throwing
        val roSlot = inst.resolveDynamoSlot("roStr")
        inst.writeDynamoSlot(roSlot, "fixed")
        // Out-of-bounds writeDynamoSlot is a no-op
        inst.writeDynamoSlot(9999, "ignored")

        // ChildOtherPkg sees protLong but not otherPkgPrivate
        val otherCls = compiled.loadedClasses.getValue("com.example.extshape.ChildOtherPkg")
        val otherInst = otherCls.getConstructor().newInstance() as DynamoShapeObject
        expect(otherInst.resolveDynamoSlot("protLong") >= 0).toBe(true)
        expect(otherInst.resolveDynamoSlot("otherPkgPrivate")).toBe(-1)

        // ImplDerivedShape has empty fields list (0-field resolve/read/write)
        val emptyShapeCls = compiled.loadedClasses.getValue("com.example.extshape.ImplDerivedShape")
        val emptyShapeInst = emptyShapeCls.getConstructor().newInstance() as DynamoShapeObject
        expect(emptyShapeInst.resolveDynamoSlot("anything")).toBe(-1)
        expect(emptyShapeInst.readDynamoSlot(0)).toBeNull()
        emptyShapeInst.writeDynamoSlot(0, "x")

        // ChildOfColliding skipped private field from non-shape parent
        val colChildCls = compiled.loadedClasses.getValue("com.example.extshape.ChildOfColliding")
        val colChildInst = colChildCls.getConstructor().newInstance() as DynamoShapeObject
        expect(colChildInst.resolveDynamoSlot("hiddenPriv")).toBe(-1)
        expect(colChildInst.resolveDynamoSlot("ownField")).toBe(0)

        compiled.close()
        parentCl.close()
    }

    it("testEmitterOpcodesFinallyNestingGeneratorsDynamicFieldsAndClassWriterSignatures") {
        val hooks = GapTrackingHooks()

        // 1. Nested try-finally: inner finally returns (jumps to outer finally), inner finally exits to outer/beyond,
        //    finally self-loop, RETURN_VOID inside try with primitive returnType, non-Throwable catchTypeFqn
        val nestedFinFn = DynamoIrBuilder("nestedFin", "nestedFin", params = listOf(DynamoParamDecl("mode", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")       // 0
            val outerTry = createBlock("outerTry") // 1
            val innerTry = createBlock("innerTry") // 2
            val innerFin = createBlock("innerFin") // 3
            val outerAfter = createBlock("outerAfter") // 4
            val outerFin = createBlock("outerFin") // 5
            val beyond = createBlock("beyond")     // 6
            val beyond2 = createBlock("beyond2")   // 7

            val mode = allocReg(DynamoType.I64)
            val zero = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val two = allocReg(DynamoType.I64)
            val three = allocReg(DynamoType.I64)
            val cond = allocReg(DynamoType.Bool)
            val acc = allocReg(DynamoType.I64)
            val loopCnt = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(mode, 0)
            constI64(zero, 0L)
            constI64(one, 1L)
            constI64(two, 2L)
            constI64(three, 3L)
            constI64(acc, 0L)
            constI64(loopCnt, 0L)
            jump(outerTry)

            switchToBlock(outerTry)
            cmpI64(cond, mode, zero, DynamoCmpPredicate.EQ)
            branchIfTrue(cond, innerTry, beyond2)

            switchToBlock(innerTry)
            cmpI64(cond, mode, one, DynamoCmpPredicate.EQ)
            branchIfTrue(cond, beyond, outerAfter)

            // innerFin has a self-loop (target == fromBlock) and a RETURN inside outerTry!
            switchToBlock(innerFin)
            cmpI64(cond, loopCnt, zero, DynamoCmpPredicate.EQ)
            addI64(loopCnt, loopCnt, one)
            addI64(acc, acc, one)
            branchIfTrue(cond, innerFin, outerAfter)

            switchToBlock(outerAfter)
            ret(acc)

            switchToBlock(outerFin)
            addI64(acc, acc, two)
            nop()
            retVoid() // wait: outerFin cannot end in retVoid unless it's the finally terminator? Actually retVoid inside finally hits owningFinally != null!

            switchToBlock(beyond)
            addI64(acc, acc, three)
            ret(acc)

            switchToBlock(beyond2)
            retVoid()

            addTryRegion(innerTry, innerTry, innerFin, finallyBlock = innerFin)
            addTryRegion(outerTry, outerAfter, outerFin, finallyBlock = outerFin)
        }.build()

        // Dedicated function for inner finally returning to outer finally
        val innerFinReturnFn = DynamoIrBuilder("innerFinRet", "innerFinRet", returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")       // 0
            val outerTry = createBlock("outerTry") // 1
            val innerTry = createBlock("innerTry") // 2
            val innerFin = createBlock("innerFin") // 3
            val outerFin = createBlock("outerFin") // 4

            val retVal = allocReg(DynamoType.I64)
            switchToBlock(entry)
            constI64(retVal, 10L)
            jump(outerTry)

            switchToBlock(outerTry)
            jump(innerTry)

            switchToBlock(innerTry)
            jump(innerFin)

            // innerFin executes RETURN inside outerTry -> jumps to outer.returnTrampoline!
            switchToBlock(innerFin)
            ret(retVal)

            switchToBlock(outerFin)
            retVoid()

            addTryRegion(innerTry, innerTry, innerFin, finallyBlock = innerFin)
            addTryRegion(outerTry, innerFin, outerFin, finallyBlock = outerFin)
        }.build()

        // Multi-exit from inner try past outer finally (tableswitch in innerFin epilogue)
        val multiExitFinFn = DynamoIrBuilder("multiExitFin", "multiExitFin", params = listOf(DynamoParamDecl("mode", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")       // 0
            val outerTry = createBlock("outerTry") // 1
            val innerTry = createBlock("innerTry") // 2
            val innerTry2 = createBlock("innerTry2") // 3
            val innerFin = createBlock("innerFin") // 4
            val outerFin = createBlock("outerFin") // 5
            val exit1 = createBlock("exit1")       // 6
            val exit2 = createBlock("exit2")       // 7

            val mode = allocReg(DynamoType.I64)
            val zero = allocReg(DynamoType.I64)
            val cond = allocReg(DynamoType.Bool)
            val retVal = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(mode, 0)
            constI64(zero, 0L)
            jump(outerTry)

            switchToBlock(outerTry)
            jump(innerTry)

            switchToBlock(innerTry)
            cmpI64(cond, mode, zero, DynamoCmpPredicate.EQ)
            branchIfTrue(cond, exit1, innerTry2)

            switchToBlock(innerTry2)
            jump(exit2)

            switchToBlock(innerFin)
            retVoid()

            switchToBlock(outerFin)
            retVoid()

            switchToBlock(exit1)
            constI64(retVal, 100L)
            ret(retVal)

            switchToBlock(exit2)
            constI64(retVal, 200L)
            ret(retVal)

            addTryRegion(innerTry, innerTry2, innerFin, finallyBlock = innerFin)
            addTryRegion(outerTry, innerFin, outerFin, finallyBlock = outerFin)
        }.build()

        // Single-exit from inner try past outer finally + RETURN_VOID on primitive I64 inside try with finally
        val singleExitInnerFinFn = DynamoIrBuilder("singleExitFin", "singleExitFin", params = listOf(DynamoParamDecl("flag", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")       // 0
            val outerTry = createBlock("outerTry") // 1
            val innerTry = createBlock("innerTry") // 2
            val innerFin = createBlock("innerFin") // 3
            val outerFin = createBlock("outerFin") // 4
            val outside = createBlock("outside")   // 5

            val flag = allocReg(DynamoType.Bool)
            val r = allocReg(DynamoType.I64)
            switchToBlock(entry)
            loadParam(flag, 0)
            jump(outerTry)

            switchToBlock(outerTry)
            jump(innerTry)

            switchToBlock(innerTry)
            branchIfTrue(flag, outside, innerFin)

            switchToBlock(innerFin)
            retVoid()

            switchToBlock(outerFin)
            retVoid()

            switchToBlock(outside)
            constI64(r, 77L)
            ret(r)

            addTryRegion(innerTry, innerTry, innerFin, finallyBlock = innerFin)
            addTryRegion(outerTry, innerFin, outerFin, finallyBlock = outerFin)
        }.build()

        // Try-catch with non-Throwable known catchTypeFqn ("java.lang.String") + CATCH_EXCEPTION outside try + UNBOX prim->prim + ArrayOf/MapOf convert
        val tryNonThrowableAndUnboxFn = DynamoIrBuilder(
            id = "tryAndUnbox",
            name = "tryAndUnbox",
            params = listOf(DynamoParamDecl("x", DynamoType.I64), DynamoParamDecl("d", DynamoType.F64)),
            returnType = DynamoType.I32
        ).apply {
            val entry = createBlock("entry")
            val catchB = createBlock("catchB")
            val x = allocReg(DynamoType.I64)
            val d = allocReg(DynamoType.F64)
            val unboxedI32 = allocReg(DynamoType.I32)
            val unboxedI64 = allocReg(DynamoType.I64)
            val ex = allocReg(DynamoType.Dynamic)
            val arrReg = allocReg(DynamoType.ArrayOf(DynamoType.I64))
            val mapReg = allocReg(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))

            switchToBlock(entry)
            loadParam(x, 0); loadParam(d, 1)
            unbox(unboxedI32, x, DynamoType.I32)
            unbox(unboxedI64, d, DynamoType.I64)
            catchException(ex) // pendingExSlot < 0 outside try? Wait: function has tryRegion so pendingExSlot >= 0; we also test outside try below!
            // Box dynamic null to ArrayOf / MapOf via emitConvert(Dynamic -> ArrayOf / MapOf)
            constNull(ex)
            move(arrReg, ex)
            move(mapReg, ex)
            ret(unboxedI32)

            switchToBlock(catchB)
            catchException(ex)
            constI32(unboxedI32, -1)
            ret(unboxedI32)

            addTryRegion(entry, entry, catchB, catchReg = ex, catchTypeFqn = "java.lang.String")
        }.build()

        val catchNoTryFn = DynamoIrBuilder("catchNoTry", "catchNoTry", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val dst = allocReg(DynamoType.I64)
            catchException(dst)
            ret(dst)
        }.build()

        // Generator with BOTH back-edge loop AND tryRegion
        val genLoopTryFn = DynamoIrBuilder(
            id = "genLoopTry",
            name = "genLoopTry",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.Dynamic,
            isGenerator = true
        ).apply {
            val entry = createBlock("entry")
            val loop = createBlock("loop")
            val body = createBlock("body")
            val done = createBlock("done")
            val catchB = createBlock("catchB")

            val n = allocReg(DynamoType.I64)
            val i = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val cond = allocReg(DynamoType.Bool)
            val sent = allocReg(DynamoType.Dynamic)
            val ex = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            loadParam(n, 0)
            constI64(i, 0L)
            constI64(one, 1L)
            jump(loop)

            switchToBlock(loop)
            cmpI64(cond, i, n, DynamoCmpPredicate.LT)
            branchIfTrue(cond, body, done)

            switchToBlock(body)
            yieldValue(sent, i)
            addI64(i, i, one)
            jump(loop)

            switchToBlock(done)
            ret(i)

            switchToBlock(catchB)
            catchException(ex)
            ret(i)

            addTryRegion(loop, body, catchB, catchReg = ex)
        }.build()

        // Closure reading capture via LOAD_PARAM (idx >= params.size) + generic closure + param annotation
        val closureBody = DynamoIrBuilder(
            id = "capByParam",
            name = "capByParam",
            params = listOf(
                DynamoParamDecl("arg", DynamoType.I64, annotations = listOf(DynamoAnnotation("com.example.Ann")))
            ),
            returnType = DynamoType.I64,
            typeParameters = listOf("T"),
            captureNames = listOf("cap0")
        ).apply {
            createBlock("entry")
            val arg = allocReg(DynamoType.I64)
            val cap = allocReg(DynamoType.I64)
            val sum = allocReg(DynamoType.I64)
            loadParam(arg, 0)
            loadParam(cap, 1) // capture loaded via LOAD_PARAM!
            addI64(sum, arg, cap)
            ret(sum)
        }.build()
        val makeCapClosureFn = DynamoIrBuilder("makeCapClosure", "makeCapClosure", returnType = DynamoType.Dynamic).apply {
            createBlock("entry")
            val cap = allocReg(DynamoType.I64)
            val cl = allocReg(DynamoType.Dynamic)
            constI64(cap, 40L)
            makeClosure(cl, "capByParam", intArrayOf(cap))
            ret(cl)
        }.build()

        // Enum with instance method + CALL_VIRTUAL on enum, Dynamic-this CALL_VIRTUAL, missing trailing arg CALL_VIRTUAL,
        // NEW_INSTANCE mismatched argCount, Dynamic fields with primitive initializers, ArrayOf(GenericRef) signature
        val myEnum = DynamoEnumDecl(
            name = "GapEnum",
            packageName = "com.example.emgap",
            entries = listOf(DynamoEnumEntryDecl("FIRST")),
            methods = listOf(
                DynamoMethodDecl(
                    name = "ping",
                    function = DynamoIrBuilder(
                        id = "GapEnum.ping",
                        name = "ping",
                        params = listOf(DynamoParamDecl("x", DynamoType.I64)),
                        returnType = DynamoType.I64
                    ).apply {
                        createBlock("entry")
                        val selfDyn = allocReg(DynamoType.Dynamic)
                        val x = allocReg(DynamoType.I64)
                        val r = allocReg(DynamoType.I64)
                        loadThis(selfDyn)
                        loadParam(x, 0)
                        callVirtual(r, selfDyn, "pong", intArrayOf(x))
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "pong",
                    function = DynamoIrBuilder(
                        id = "GapEnum.pong",
                        name = "pong",
                        params = listOf(DynamoParamDecl("x", DynamoType.I64)),
                        returnType = DynamoType.I64
                    ).apply {
                        createBlock("entry"); val x = allocReg(DynamoType.I64); loadParam(x, 0); ret(x)
                    }.build()
                )
            )
        )

        val gapCls = DynamoClassDecl(
            name = "DynInitBox",
            packageName = "com.example.emgap",
            fields = listOf(
                DynamoFieldDecl("fBool", DynamoType.Dynamic, initialValue = true, hasExplicitInitializer = true),
                DynamoFieldDecl("fByte", DynamoType.Dynamic, initialValue = 1.toByte(), hasExplicitInitializer = true),
                DynamoFieldDecl("fShort", DynamoType.Dynamic, initialValue = 2.toShort(), hasExplicitInitializer = true),
                DynamoFieldDecl("fInt", DynamoType.Dynamic, initialValue = 3, hasExplicitInitializer = true),
                DynamoFieldDecl("fLong", DynamoType.Dynamic, initialValue = 4L, hasExplicitInitializer = true),
                DynamoFieldDecl("fFloat", DynamoType.Dynamic, initialValue = 1.5f, hasExplicitInitializer = true),
                DynamoFieldDecl("fDouble", DynamoType.Dynamic, initialValue = 2.5, hasExplicitInitializer = true),
                DynamoFieldDecl("fGenArr", DynamoType.ArrayOf(DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)))),
                DynamoFieldDecl("fVoidArr", DynamoType.ArrayOf(DynamoType.Void))
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("DynInitBox.<init>", "<init>", returnType = DynamoType.Void).apply {
                        createBlock("entry"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    name = "twoArg",
                    function = DynamoIrBuilder(
                        id = "DynInitBox.twoArg",
                        name = "twoArg",
                        params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
                        returnType = DynamoType.I64
                    ).apply {
                        val entry = createBlock("entry")
                        val catchB = createBlock("catchB")
                        val selfReg = allocReg(DynamoType.Dynamic)
                        val otherReg = allocReg(DynamoType.I64)
                        val a = allocReg(DynamoType.I64)
                        val b = allocReg(DynamoType.I64)
                        val out = allocReg(DynamoType.I64)
                        val ex = allocReg(DynamoType.Dynamic)
                        switchToBlock(entry)
                        loadThis(selfReg)
                        constI64(otherReg, 1L)
                        move(selfReg, otherReg) // overwrites knownThisReg with non-this reg
                        loadParam(a, 0); loadParam(b, 1)
                        addI64(out, a, b)
                        ret(out)

                        switchToBlock(catchB)
                        catchException(ex)
                        constI64(out, -1L)
                        ret(out)
                        addTryRegion(entry, entry, catchB, catchReg = ex) // triggers catchRegBlocked in computeAlwaysThisRegisters
                    }.build()
                )
            )
        )

        val callerEnumAndBoxFn = DynamoIrBuilder("callEnumAndBox", "callEnumAndBox", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val enumVal = allocReg(DynamoType.Ref("com.example.emgap.GapEnum"))
            val box = allocReg(DynamoType.Ref("com.example.emgap.DynInitBox"))
            val mismatchNew = allocReg(DynamoType.Dynamic)
            val arg = allocReg(DynamoType.I64)
            val res1 = allocReg(DynamoType.I64)
            val res2 = allocReg(DynamoType.I64)
            val unk = allocReg(DynamoType.Dynamic)
            val sum = allocReg(DynamoType.I64)

            getStatic(enumVal, "com.example.emgap.GapEnum.FIRST")
            constI64(arg, 15L)
            callVirtual(res1, enumVal, "ping", intArrayOf(arg))

            newInstance(box, "com.example.emgap.DynInitBox")
            // Call twoArg with only 1 arg instead of 2 -> emitZeroValue for missing 2nd arg!
            callVirtual(res2, box, "twoArg", intArrayOf(arg))

            // Mismatched ctor arg count -> resolveConstructor returns null -> hooks.newInstance
            newInstance(mismatchNew, "com.example.emgap.DynInitBox", intArrayOf(arg))
            // Unresolved virtual method on Dynamic -> functionNeedsHooks = true
            callVirtual(unk, mismatchNew, "noSuchVirt", intArrayOf())

            addI64(sum, res1, res2)
            ret(sum)
        }.build()

        // 3 functions with same name -> uniqueMethodName collision loop (idx++ at line 2225)
        val same1 = DynamoIrBuilder("s1", "same", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 1L); ret(r)
        }.build()
        val same2 = DynamoIrBuilder("s2", "same", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 2L); ret(r)
        }.build()
        val same3 = DynamoIrBuilder("s3", "same", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 3L); ret(r)
        }.build()

        // Namespace holder collision with existing class name
        val nsColliderCls = DynamoClassDecl(name = "ColliderNs", packageName = "com.example.emgap")
        val nsColliderNs = DynamoNamespaceDecl(
            name = "ColliderNs",
            functions = listOf(DynamoIrBuilder("colNsFn", "colNsFn", returnType = DynamoType.I64).apply {
                createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 66L); ret(r)
            }.build())
        )

        val mod = DynamoModule(
            name = "EmitterGapMod",
            packageName = "com.example.emgap",
            classes = listOf(gapCls, nsColliderCls),
            enums = listOf(myEnum),
            namespaces = listOf(nsColliderNs),
            functions = listOf(
                nestedFinFn,
                innerFinReturnFn,
                multiExitFinFn,
                singleExitInnerFinFn,
                tryNonThrowableAndUnboxFn,
                catchNoTryFn,
                genLoopTryFn,
                closureBody,
                makeCapClosureFn,
                callerEnumAndBoxFn,
                same1,
                same2,
                same3
            )
        )

        val compiled = strictO0Engine().compileModule(mod, hooks)
        expect(compiled.invokeFunction("innerFinRet")).toBe(10L)
        expect(compiled.invokeFunction("multiExitFin", arrayOf(0L))).toBe(100L)
        expect(compiled.invokeFunction("multiExitFin", arrayOf(1L))).toBe(200L)
        expect(compiled.invokeFunction("singleExitFin", arrayOf(true))).toBe(77L)
        expect(compiled.invokeFunction("singleExitFin", arrayOf(false))).toBe(77L)
        expect(compiled.invokeFunction("tryAndUnbox", arrayOf(12L, 3.7))).toBe(12)
        expect(compiled.invokeFunction("catchNoTry")).toBe(0L)
        expect(compiled.invokeFunction("callEnumAndBox")).toBe(15L)
        expect(compiled.invokeFunction("colNsFn")).toBe(66L)
        expect(compiled.invokeFunction("s3")).toBe(3L)

        val boxCls = compiled.loadedClasses.getValue("com.example.emgap.DynInitBox")
        val boxInst = boxCls.getConstructor().newInstance()
        expect(boxCls.getField("fBool").get(boxInst)).toBe(true)
        expect(boxCls.getField("fByte").get(boxInst)).toBe(1.toByte())
        expect(boxCls.getField("fShort").get(boxInst)).toBe(2.toShort())
        expect(boxCls.getField("fInt").get(boxInst)).toBe(3)
        expect(boxCls.getField("fLong").get(boxInst)).toBe(4L)
        expect(boxCls.getField("fFloat").get(boxInst)).toBe(1.5f)
        expect(boxCls.getField("fDouble").get(boxInst)).toBe(2.5)

        val gen = compiled.invokeFunction("genLoopTry", arrayOf(2L)) as JvmGenerator
        expect(gen.asSequence().toList()).toEqual(listOf(0L, 1L))

        val closure = compiled.invokeFunction("makeCapClosure") as DynamoCallable
        expect(closure.callArray(null, arrayOf(2L))).toBe(42L)

        // Direct JvmClassFileWriter error branches for YIELD in non-generator and GUARD_TYPE without typeArg
        val yieldInvalid = DynamoIrBuilder("badYield", "badYield", returnType = DynamoType.Void).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.Dynamic)
            yieldValue(r, r)
            retVoid()
        }.build()
        expect {
            val em = JvmMethodCodeEmitter(
                ownerInternalName = "com/example/bad/BadYieldMod",
                methodName = "badYield",
                methodDescriptor = "()V",
                isStatic = true,
                constantPool = JvmConstantPoolBuilder()
            )
            em.emitFunctionBody(yieldInvalid, JvmMethodCodeEmitter.ModuleCompileContext())
        }.toThrow(IllegalStateException::class)

        val guardNullType = DynamoIrBuilder("badGuard", "badGuard", returnType = DynamoType.Void).apply {
            val b0 = createBlock("entry")
            val b1 = createBlock("pass")
            val r = allocReg(DynamoType.Dynamic)
            emit(com.nexustools.jitdynamo.ir.DynamoInstruction(DynamoOpcode.GUARD_TYPE, srcA = r, targetBlock = b1, falseBlock = b1, typeArg = null))
            switchToBlock(b1)
            retVoid()
        }.build()
        expect {
            JvmClassFileWriter().emitModule(DynamoModule("BadGuardMod", "com.example.bad", functions = listOf(guardNullType)))
        }.toThrow(IllegalStateException::class)

        // Also check nestedFin executes cleanly (innerFin self-loop runs twice: acc = 2)
        expect(compiled.invokeFunction("nestedFin", arrayOf(0L))).toBe(2L)
        compiled.close()
    }

    it("testLowLevelStackMapEdgeCasesWideBranchesInterfaceInvokeAndErrorChecks") {
        val ownerInternal = "com/example/verify/GapLowLevel"
        val cp = JvmConstantPoolBuilder()
        val methods = ArrayList<JvmClassFileWriter.MethodSpec>()

        // 1. StackMap edges: slot overwrite Long->Long at slot+1, Long->Int at slot, Int vs String merge,
        //    mismatched incoming locals size, FileNotFoundException+EOFException->IOException,
        //    IllegalArgumentException+StringBuilder->Object, emitIflt/Ifge/Ifgt/Ifle, wide iinc,
        //    emitInvokeStatic(isInterface=true) & emitInvokeSpecial(isInterface=true)
        run {
            val emitter = JvmMethodCodeEmitter(
                ownerInternalName = ownerInternal,
                methodName = "stackAndIface",
                methodDescriptor = "(I)I",
                isStatic = true,
                constantPool = cp
            )
            val negLbl = emitter.newLabel()
            val nonNegLbl = emitter.newLabel()
            val posLbl = emitter.newLabel()
            val zeroLbl = emitter.newLabel()
            val branchObj = emitter.newLabel()
            val joinMerge = emitter.newLabel()
            val exBranch2 = emitter.newLabel()
            val exJoin = emitter.newLabel()
            val objBranch2 = emitter.newLabel()
            val objJoin = emitter.newLabel()

            emitter.emitIload(0)
            emitter.emitIflt(negLbl)
            emitter.emitIload(0)
            emitter.emitIfge(nonNegLbl)

            emitter.mark(negLbl)
            emitter.emitIconst(-1)
            emitter.emitOp(0xAC)

            emitter.mark(nonNegLbl)
            emitter.emitIload(0)
            emitter.emitIfgt(posLbl)
            emitter.emitIload(0)
            emitter.emitIfle(zeroLbl)

            emitter.mark(posLbl)
            // Long at slot 2..3 overwritten by Long at slot 1..2 (invalidates slot 3)
            emitter.emitLconst(10L)
            emitter.emitLstore(2)
            emitter.emitLconst(20L)
            emitter.emitLstore(1)
            // Long at slot 4..5 overwritten by Int at slot 4 (invalidates slot 5)
            emitter.emitLconst(30L)
            emitter.emitLstore(4)
            emitter.emitIconst(7)
            emitter.emitIstore(4)

            // Branch merge: slot 6 is Integer in one arm, String in the other (merges to Top), and arm2 writes slot 8
            emitter.emitIload(0)
            emitter.emitIconst(1)
            emitter.emitJump(0x9F, branchObj)
            emitter.emitIconst(5)
            emitter.emitIstore(6)
            emitter.emitGoto(joinMerge)

            emitter.mark(branchObj)
            emitter.emitLdcString("obj")
            emitter.emitAstore(6)
            emitter.emitIconst(9)
            emitter.emitIstore(8)

            emitter.mark(joinMerge)
            // Wide iinc on slot >= 256 and increment > Byte.MAX_VALUE
            emitter.emitIconst(10)
            emitter.emitIstore(260)
            emitter.emitIinc(260, 1)
            emitter.emitIinc(260, 300)
            // Invoke static interface method Comparator.reverseOrder()
            emitter.emitInvokeStatic("java/util/Comparator", "reverseOrder", "()Ljava/util/Comparator;", isInterface = true)
            emitter.emitOp(0x57) // pop
            emitter.emitIload(260)
            emitter.emitOp(0xAC)

            emitter.mark(zeroLbl)
            // Common superclass traversal: FileNotFoundException + EOFException -> IOException
            emitter.emitIload(0)
            emitter.emitIfne(exBranch2)
            emitter.emitNew("java/io/FileNotFoundException")
            emitter.emitOp(0x59)
            emitter.emitLdcString("fnf")
            emitter.emitInvokeSpecial("java/io/FileNotFoundException", "<init>", "(Ljava/lang/String;)V")
            emitter.emitGoto(exJoin)
            emitter.mark(exBranch2)
            emitter.emitNew("java/io/EOFException")
            emitter.emitOp(0x59)
            emitter.emitLdcString("eof")
            emitter.emitInvokeSpecial("java/io/EOFException", "<init>", "(Ljava/lang/String;)V")
            emitter.mark(exJoin)
            emitter.emitAstore(7)

            // Common superclass traversal up to Object: IllegalArgumentException + StringBuilder
            emitter.emitIload(0)
            emitter.emitIfne(objBranch2)
            emitter.emitNew("java/lang/IllegalArgumentException")
            emitter.emitOp(0x59)
            emitter.emitInvokeSpecial("java/lang/IllegalArgumentException", "<init>", "()V")
            emitter.emitGoto(objJoin)
            emitter.mark(objBranch2)
            emitter.emitNew("java/lang/StringBuilder")
            emitter.emitOp(0x59)
            emitter.emitInvokeSpecial("java/lang/StringBuilder", "<init>", "()V")
            emitter.mark(objJoin)
            emitter.emitAstore(8)

            emitter.emitIconst(0)
            emitter.emitOp(0xAC)

            methods.add(
                JvmClassFileWriter.MethodSpec(
                    JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_STATIC,
                    "stackAndIface",
                    "(I)I",
                    emitter.buildCodeAttributeBytes()
                )
            )
        }

        // 2. Instance method implementing java/util/function/Predicate and invoking Predicate.negate via invokespecial isInterface=true
        run {
            val ctor = JvmMethodCodeEmitter(ownerInternal, "<init>", "()V", false, cp).apply {
                emitAload(0)
                emitInvokeSpecial("java/lang/Object", "<init>", "()V")
                emitOp(0xB1)
            }
            methods.add(JvmClassFileWriter.MethodSpec(JvmClassFileWriter.ACC_PUBLIC, "<init>", "()V", ctor.buildCodeAttributeBytes()))

            val testM = JvmMethodCodeEmitter(ownerInternal, "test", "(Ljava/lang/Object;)Z", false, cp).apply {
                emitIconst(1)
                emitOp(0xAC)
            }
            methods.add(JvmClassFileWriter.MethodSpec(JvmClassFileWriter.ACC_PUBLIC, "test", "(Ljava/lang/Object;)Z", testM.buildCodeAttributeBytes()))

            val superNegate = JvmMethodCodeEmitter(ownerInternal, "callSuperNegate", "()Ljava/util/function/Predicate;", false, cp).apply {
                emitAload(0)
                emitInvokeSpecial("java/util/function/Predicate", "negate", "()Ljava/util/function/Predicate;", isInterface = true)
                emitOp(0xB0)
            }
            methods.add(
                JvmClassFileWriter.MethodSpec(
                    JvmClassFileWriter.ACC_PUBLIC,
                    "callSuperNegate",
                    "()Ljava/util/function/Predicate;",
                    superNegate.buildCodeAttributeBytes()
                )
            )
        }

        // 3. Wide branch inversion across all remaining conditional opcodes:
        //    iflt(0x9B), ifge(0x9C), ifgt(0x9D), ifle(0x9E), if_icmpne(0xA0),
        //    if_icmplt(0xA1), if_icmpge(0xA2), if_icmpgt(0xA3), if_icmple(0xA4),
        //    if_acmpeq(0xA5), if_acmpne(0xA6), ifnonnull(0xC7)
        run {
            val emitter = JvmMethodCodeEmitter(ownerInternal, "widenAll", "(I)I", true, cp)
            val targets = List(12) { emitter.newLabel() }

            emitter.emitIload(0); emitter.emitIflt(targets[0])
            emitter.emitIload(0); emitter.emitIconst(100); emitter.emitOp(0x64); emitter.emitIfge(targets[1]) // x - 100 >= 0
            emitter.emitIload(0); emitter.emitIconst(50); emitter.emitOp(0x64); emitter.emitIfgt(targets[2])  // x - 50 > 0
            emitter.emitIload(0); emitter.emitIfle(targets[3]) // x <= 0
            emitter.emitIload(0); emitter.emitIconst(10); emitter.emitJump(0xA0, targets[4]) // if_icmpne 10
            emitter.emitIload(0); emitter.emitIconst(20); emitter.emitJump(0xA1, targets[5]) // if_icmplt 20
            emitter.emitIload(0); emitter.emitIconst(5); emitter.emitJump(0xA2, targets[6])  // if_icmpge 5
            emitter.emitIload(0); emitter.emitIconst(3); emitter.emitJump(0xA3, targets[7])  // if_icmpgt 3
            emitter.emitIload(0); emitter.emitIconst(2); emitter.emitJump(0xA4, targets[8])  // if_icmple 2
            emitter.emitAconstNull(); emitter.emitAconstNull(); emitter.emitJump(0xA5, targets[9]) // if_acmpeq
            emitter.emitLdcString("a"); emitter.emitAconstNull(); emitter.emitJump(0xA6, targets[10]) // if_acmpne
            emitter.emitLdcString("b"); emitter.emitIfnonnull(targets[11]) // ifnonnull

            repeat(34_000) { emitter.emitNop() }
            emitter.emitIconst(0)
            emitter.emitOp(0xAC)

            for (i in targets.indices) {
                emitter.mark(targets[i])
                emitter.emitIconst(i + 1)
                emitter.emitOp(0xAC)
            }

            methods.add(
                JvmClassFileWriter.MethodSpec(
                    JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_STATIC,
                    "widenAll",
                    "(I)I",
                    emitter.buildCodeAttributeBytes()
                )
            )
        }

        val classBytes = JvmClassFileWriter().assembleClassFile(
            constantPool = cp,
            accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_SUPER,
            thisInternalName = ownerInternal,
            superInternalName = "java/lang/Object",
            interfaces = listOf("java/util/function/Predicate"),
            fields = emptyList(),
            methods = methods,
            sourceFile = "GapLowLevel.kt"
        )
        DynamoClassLoader().use { loader ->
            val cls = loader.defineAll(mapOf("com.example.verify.GapLowLevel" to classBytes)).values.first()
            val stackAndIface = cls.getMethod("stackAndIface", Int::class.javaPrimitiveType)
            expect(stackAndIface.invoke(null, -5)).toBe(-1)
            expect(stackAndIface.invoke(null, 0)).toBe(0)
            expect(stackAndIface.invoke(null, 1)).toBe(311)
            expect(stackAndIface.invoke(null, 2)).toBe(311)

            val inst = cls.getConstructor().newInstance()
            @Suppress("UNCHECKED_CAST")
            val negated = cls.getMethod("callSuperNegate").invoke(inst) as java.util.function.Predicate<Any?>
            expect(negated.test("x")).toBe(false)

            val widenAll = cls.getMethod("widenAll", Int::class.javaPrimitiveType)
            expect(widenAll.invoke(null, -1)).toBe(1)
            expect(widenAll.invoke(null, 100)).toBe(2)
            expect(widenAll.invoke(null, 51)).toBe(3)
            expect(widenAll.invoke(null, 0)).toBe(4)
            expect(widenAll.invoke(null, 11)).toBe(5)
            expect(widenAll.invoke(null, 10)).toBe(6)
        }

        // Error checks: unbound exception label, unsupported ConstantValue, StackMap stack depth mismatch, moduleSuperResolver fallback
        val errEmitter = JvmMethodCodeEmitter("com/example/Err", "m", "()V", true, JvmConstantPoolBuilder())
        val s = errEmitter.newLabel(); val e = errEmitter.newLabel(); val h = errEmitter.newLabel()
        errEmitter.mark(s); errEmitter.emitOp(0xB1); errEmitter.mark(e)
        errEmitter.addTryCatch(s, e, h) // h is unbound!
        expect { errEmitter.buildCodeAttributeBytes() }.toThrow(IllegalArgumentException::class)

        expect {
            JvmClassFileWriter().assembleClassFile(
                constantPool = JvmConstantPoolBuilder(),
                accessFlags = JvmClassFileWriter.ACC_PUBLIC,
                thisInternalName = "com/example/BadCv",
                superInternalName = "java/lang/Object",
                interfaces = emptyList(),
                fields = listOf(JvmClassFileWriter.FieldSpec(JvmClassFileWriter.ACC_PUBLIC, "f", "Ljava/lang/Object;", constantValue = Any())),
                methods = emptyList()
            )
        }.toThrow(IllegalArgumentException::class)

        // Direct JvmStackMapFrameGenerator: stack depth mismatch & moduleSuperResolver merging module class + JDK class
        val mismatchEmitter = JvmMethodCodeEmitter("com/example/Mismatch", "m", "(Z)V", true, JvmConstantPoolBuilder())
        val lbl = mismatchEmitter.newLabel()
        mismatchEmitter.emitIload(0)
        mismatchEmitter.emitIfeq(lbl)
        mismatchEmitter.emitIconst(1) // stack depth = 1 at jump target lbl vs depth = 0 on fallthrough!
        mismatchEmitter.mark(lbl)
        mismatchEmitter.emitOp(0xB1)
        expect { mismatchEmitter.buildCodeAttributeBytes() }.toThrow(IllegalStateException::class)

        // moduleSuperResolver merging unknown module class (extends IllegalArgumentException) vs IllegalStateException
        val resolverCp = JvmConstantPoolBuilder()
        val mergeCodeEmitter = JvmMethodCodeEmitter("com/example/MergeMod", "m", "(Z)Ljava/lang/Object;", true, resolverCp).apply {
            val br = newLabel()
            val join = newLabel()
            emitIload(0)
            emitIfeq(br)
            emitAconstNull()
            emitCheckcast("com/example/ModSubIllegalArg")
            emitGoto(join)
            mark(br)
            emitAconstNull()
            emitCheckcast("java/lang/IllegalStateException")
            mark(join)
            emitOp(0xB0)
        }
        val resolverGen = JvmStackMapFrameGenerator(
            ownerInternalName = "com/example/MergeMod",
            methodName = "m",
            methodDescriptor = "(Z)Ljava/lang/Object;",
            isStatic = true,
            constantPool = resolverCp,
            moduleSuperResolver = { name -> if (name == "com/example/ModSubIllegalArg") "java/lang/IllegalArgumentException" else null }
        )
        // Extract raw code bytes from emitter via reflection? Instead build a ClassWriter-style check:
        // buildCodeAttributeBytes() only creates stackMapGen without moduleSuperResolver, so test resolverGen.analyze directly!
        val fakeAttr = mergeCodeEmitter.buildCodeAttributeBytes()
        val rawLen = ((fakeAttr[4].toInt() and 0xFF) shl 24) or ((fakeAttr[5].toInt() and 0xFF) shl 16) or ((fakeAttr[6].toInt() and 0xFF) shl 8) or (fakeAttr[7].toInt() and 0xFF)
        val rawCode = fakeAttr.copyOfRange(8, 8 + rawLen)
        val resolvedAnalysis = resolverGen.analyze(rawCode, emptyList())
        expect(resolvedAnalysis.frames.isNotEmpty()).toBe(true)
    }

    it("testBootstrapPicHandleMissExistingSlotAndRuntimeIcHits") {
        val hooks = GapTrackingHooks()
        val fn = DynamoIrBuilder(
            id = "picExistingSlotFn",
            name = "picExistingSlotFn",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic), DynamoParamDecl("v", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val obj = allocReg(DynamoType.Dynamic)
            val v = allocReg(DynamoType.Dynamic)
            val g1 = allocReg(DynamoType.Dynamic)
            val g2 = allocReg(DynamoType.Dynamic)
            val c1 = allocReg(DynamoType.Dynamic)
            val c2 = allocReg(DynamoType.Dynamic)
            val c3 = allocReg(DynamoType.Dynamic)
            val c4 = allocReg(DynamoType.Dynamic)
            val out = allocReg(DynamoType.Dynamic)
            loadParam(obj, 0)
            loadParam(v, 1)

            // Reuse the same icSlot across two distinct invokedynamic call sites so the 2nd site's
            // miss handler sees existing >= 0 with trackIcHitStats = true.
            val slotGet = allocIcSlot("x")
            getPropIc(g1, obj, "x", icSlot = slotGet)
            getPropIc(g2, obj, "x", icSlot = slotGet)

            val slotSet = allocIcSlot("y")
            setPropIc(obj, "y", v, icSlot = slotSet)
            setPropIc(obj, "y", g2, icSlot = slotSet)

            val slotCallDyn = allocIcSlot("fn")
            callMethodIc(c1, obj, "fn", intArrayOf(), icSlot = slotCallDyn)
            callMethodIc(c2, obj, "fn", intArrayOf(), icSlot = slotCallDyn)

            val slotCallFallback = allocIcSlot("fallbackFn")
            callMethodIc(c3, obj, "fallbackFn", intArrayOf(), icSlot = slotCallFallback)
            callMethodIc(c4, obj, "fallbackFn", intArrayOf(), icSlot = slotCallFallback)

            newArray(out, intArrayOf(g1, g2, c1, c2, c3, c4))
            ret(out)
        }.build()

        val mod = strictO0Engine().compileModule(
            DynamoModule(name = "PicHitMod", packageName = "com.example.pichit", functions = listOf(fn)),
            hooks
        )
        val shape = GapDynamicShape(
            dynamoShapeId = 8101,
            slotMap = mapOf("x" to 0, "y" to 1, "fn" to 2, "fallbackFn" to 3),
            slots = arrayOf(42, 0, { "dyn-ok" }, null)
        )
        val prevTrack = JvmHooksContext.trackIcHitStats
        JvmHooksContext.trackIcHitStats = true
        try {
            @Suppress("UNCHECKED_CAST")
            val res = mod.invokeFunction("picExistingSlotFn", arrayOf(shape, 99)) as List<Any?>
            expect(res[0]).toBe(42)
            expect(res[1]).toBe(42)
            expect(res[2]).toBe("dyn-ok")
            expect(res[3]).toBe("dyn-ok")
            expect(res[4]).toBe("method:fallbackFn:0")
            expect(res[5]).toBe("method:fallbackFn:0")
            expect(shape.readDynamoSlot(1)).toBe(42)
        } finally {
            JvmHooksContext.trackIcHitStats = prevTrack
        }
    }

    it("testFinallyEdgeCasesAndDirectEmitterHelpers") {
        val hooks = GapTrackingHooks()

        // 1. Catch body jumping out through finally (findExitingFinally inCatch branch)
        val catchExitFinallyFn = DynamoIrBuilder(
            id = "catchExitFin",
            name = "catchExitFin",
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")   // 0
            val tryB = createBlock("tryB")     // 1
            val catchB = createBlock("catchB") // 2
            val finB = createBlock("finB")     // 3
            val after = createBlock("after")   // 4

            val acc = allocReg(DynamoType.I64)
            val ten = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val msg = allocReg(DynamoType.Str)
            val ex = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            constI64(acc, 0L); constI64(ten, 10L); constI64(one, 1L)
            jump(tryB)

            switchToBlock(tryB)
            constStr(msg, "boom")
            throwEx(msg)

            switchToBlock(catchB)
            catchException(ex)
            jump(after)

            switchToBlock(finB)
            addI64(acc, acc, ten)
            retVoid()

            switchToBlock(after)
            addI64(acc, acc, one)
            ret(acc)

            addTryRegion(tryB, tryB, catchB, finallyBlock = finB, catchReg = ex)
        }.build()

        // 2. Single finally block executing RETURN (not RETURN_VOID) with no enclosing outer finally
        val finDirectRetFn = DynamoIrBuilder("finDirectRet", "finDirectRet", returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val finB = createBlock("finB")
            val r = allocReg(DynamoType.I64)

            switchToBlock(entry); jump(tryB)
            switchToBlock(tryB); jump(finB)
            switchToBlock(finB); constI64(r, 55L); ret(r)

            addTryRegion(tryB, tryB, finB, finallyBlock = finB)
        }.build()

        // 3. RETURN_VOID inside try (owningFinally == null) for primitive I64 returnType (finallyRetSlot >= 0)
        val tryRetVoidPrimFn = DynamoIrBuilder("tryRetVoidPrim", "tryRetVoidPrim", returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val finB = createBlock("finB")

            switchToBlock(entry); jump(tryB)
            switchToBlock(tryB); retVoid()
            switchToBlock(finB); nop(); retVoid()

            addTryRegion(tryB, tryB, finB, finallyBlock = finB)
        }.build()

        // 4. RETURN_VOID inside try + finally for Void returnType (Action 1 & Action 0 emitOp(0xB1))
        val tryRetVoidVoidFn = DynamoIrBuilder("tryRetVoidVoid", "tryRetVoidVoid", returnType = DynamoType.Void).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val finB = createBlock("finB")

            switchToBlock(entry); jump(tryB)
            switchToBlock(tryB); retVoid()
            switchToBlock(finB); nop(); retVoid()

            addTryRegion(tryB, tryB, finB, finallyBlock = finB)
        }.build()

        // 5. Inner finally branching to inner.catchBlock (outside outerTry), hitting outerExit.regionIndex > state.regionIndex
        //    both for single exit target and multi-exit tableswitch
        val singleExitViaCatchFn = DynamoIrBuilder("singleExitViaCatch", "singleExitViaCatch", returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")       // 0
            val outerTry = createBlock("outerTry") // 1
            val innerTry = createBlock("innerTry") // 2
            val innerFin = createBlock("innerFin") // 3
            val innerCatch = createBlock("innerCatch") // 4
            val outerFin = createBlock("outerFin") // 5
            val r = allocReg(DynamoType.I64)

            switchToBlock(entry); jump(outerTry)
            switchToBlock(outerTry); jump(innerTry)
            switchToBlock(innerTry); jump(innerFin)
            switchToBlock(innerFin); jump(innerCatch)
            switchToBlock(innerCatch); constI64(r, 42L); ret(r)
            switchToBlock(outerFin); retVoid()

            addTryRegion(innerTry, innerTry, innerCatch, finallyBlock = innerFin)
            addTryRegion(outerTry, innerFin, outerFin, finallyBlock = outerFin)
        }.build()

        val multiExitViaCatchFn = DynamoIrBuilder(
            id = "multiExitViaCatch",
            name = "multiExitViaCatch",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")       // 0
            val outerTry = createBlock("outerTry") // 1
            val innerTry = createBlock("innerTry") // 2
            val innerFin = createBlock("innerFin") // 3
            val innerCatch = createBlock("innerCatch") // 4
            val outerFin = createBlock("outerFin") // 5
            val outside = createBlock("outside")   // 6

            val flag = allocReg(DynamoType.Bool)
            val r = allocReg(DynamoType.I64)

            switchToBlock(entry); loadParam(flag, 0); jump(outerTry)
            switchToBlock(outerTry); jump(innerTry)
            switchToBlock(innerTry); jump(innerFin)
            switchToBlock(innerFin); branchIfTrue(flag, innerCatch, outside)
            switchToBlock(innerCatch); constI64(r, 42L); ret(r)
            switchToBlock(outerFin); retVoid()
            switchToBlock(outside); constI64(r, 99L); ret(r)

            addTryRegion(innerTry, innerTry, innerCatch, finallyBlock = innerFin)
            addTryRegion(outerTry, innerFin, outerFin, finallyBlock = outerFin)
        }.build()

        // 6. Misc emitter paths: F64 DYN_LT -> Bool, storeBoxed(-1), MapOf param checkcast,
        //    enum inferred backingType from entries, CALL_DIRECT to generator, superClass descriptor form, missing field
        val valEnum = DynamoEnumDecl(
            name = "ValEnum",
            packageName = "com.example.emisc",
            backingType = null,
            entries = listOf(DynamoEnumEntryDecl("FIRST", backingValue = 7L))
        )
        val baseDesc = DynamoClassDecl(
            name = "BaseDesc",
            packageName = "com.example.emisc",
            fields = listOf(DynamoFieldDecl("f", DynamoType.I64, initialValue = 9L, hasExplicitInitializer = true)),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("BaseDesc.<init>", "<init>", returnType = DynamoType.Void).apply {
                        createBlock("entry"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    name = "m",
                    function = DynamoIrBuilder("BaseDesc.m", "m", returnType = DynamoType.I64).apply {
                        createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 13L); ret(r)
                    }.build()
                )
            )
        )
        val subDesc = DynamoClassDecl(
            name = "SubDesc",
            packageName = "com.example.emisc",
            superClass = "Lcom/example/emisc/BaseDesc;",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("SubDesc.<init>", "<init>", returnType = DynamoType.Void).apply {
                        createBlock("entry"); retVoid()
                    }.build()
                )
            )
        )
        val genTargetFn = DynamoIrBuilder(
            id = "genTarget",
            name = "genTarget",
            returnType = DynamoType.Dynamic,
            isGenerator = true
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 100L)
            ret(r)
        }.build()
        val acceptMapFn = DynamoIrBuilder(
            id = "acceptMap",
            name = "acceptMap",
            params = listOf(DynamoParamDecl("m", DynamoType.MapOf(DynamoType.Str, DynamoType.I64))),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 3L)
            ret(r)
        }.build()
        val miscRunnerFn = DynamoIrBuilder(
            id = "miscRunner",
            name = "miscRunner",
            params = listOf(
                DynamoParamDecl("d1", DynamoType.F64),
                DynamoParamDecl("d2", DynamoType.F64),
                DynamoParamDecl("mapDyn", DynamoType.Dynamic),
                DynamoParamDecl("callee", DynamoType.Dynamic)
            ),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val d1 = allocReg(DynamoType.F64)
            val d2 = allocReg(DynamoType.F64)
            val mapDyn = allocReg(DynamoType.Dynamic)
            val callee = allocReg(DynamoType.Dynamic)
            val cmpRes = allocReg(DynamoType.Bool)
            val mapRes = allocReg(DynamoType.I64)
            val genObj = allocReg(DynamoType.Dynamic)
            val enReg = allocReg(DynamoType.Ref("com.example.emisc.ValEnum"))
            val enVal = allocReg(DynamoType.I64)
            val subReg = allocReg(DynamoType.Ref("com.example.emisc.SubDesc"))
            val fVal = allocReg(DynamoType.I64)
            val missVal = allocReg(DynamoType.Dynamic)
            val mVal = allocReg(DynamoType.I64)
            val acc = allocReg(DynamoType.I64)

            loadParam(d1, 0); loadParam(d2, 1); loadParam(mapDyn, 2); loadParam(callee, 3)
            dynBinary(DynamoOpcode.DYN_LT, cmpRes, d1, d2)
            callDynamic(-1, callee)
            callDirect(mapRes, "acceptMap", intArrayOf(mapDyn))
            callDirect(genObj, "genTarget", intArrayOf())
            getStatic(enReg, "com.example.emisc.ValEnum.FIRST")
            getField(enVal, enReg, "value")
            newInstance(subReg, "com.example.emisc.SubDesc")
            getField(fVal, subReg, "f")
            getField(missVal, subReg, "missingField")
            callVirtual(mVal, subReg, "m", intArrayOf())

            addI64(acc, mapRes, enVal)
            addI64(acc, acc, fVal)
            addI64(acc, acc, mVal)
            ret(acc)
        }.build()

        val mod = strictO0Engine().compileModule(
            DynamoModule(
                name = "EmiscMod",
                packageName = "com.example.emisc",
                classes = listOf(baseDesc, subDesc),
                enums = listOf(valEnum),
                functions = listOf(
                    catchExitFinallyFn,
                    finDirectRetFn,
                    tryRetVoidPrimFn,
                    tryRetVoidVoidFn,
                    singleExitViaCatchFn,
                    multiExitViaCatchFn,
                    genTargetFn,
                    acceptMapFn,
                    miscRunnerFn
                )
            ),
            hooks
        )
        expect(mod.invokeFunction("catchExitFin", emptyArray())).toBe(11L)
        expect(mod.invokeFunction("finDirectRet", emptyArray())).toBe(55L)
        expect(mod.invokeFunction("tryRetVoidPrim", emptyArray())).toBe(0L)
        mod.invokeFunction("tryRetVoidVoid", emptyArray())
        expect(mod.invokeFunction("singleExitViaCatch", emptyArray())).toBe(42L)
        expect(mod.invokeFunction("multiExitViaCatch", arrayOf(true))).toBe(42L)
        expect(
            mod.invokeFunction(
                "miscRunner",
                arrayOf(1.5, 2.5, mapOf("k" to 1L), { "ignored" })
            )
        ).toBe(3L + 7L + 9L + 13L)

        // 7. Direct emitter tests: emitIinc default increment, wide ifeq(0x99 -> 0x9A), emitGeneratorWrapperAndStep default arg
        val cp = JvmConstantPoolBuilder()
        val ownerInternal = "com/example/verify/GapEmitterExtra"
        val methods = ArrayList<JvmClassFileWriter.MethodSpec>()
        val extraEmitter = JvmMethodCodeEmitter(ownerInternal, "testIincAndWideIfeq", "(I)I", true, cp).apply {
            val targetZero = newLabel()
            emitIload(0)
            emitIinc(0) // default increment = 1
            emitIload(0)
            emitIfeq(targetZero) // 0x99 widened -> 0x9A
            repeat(34_000) { emitNop() }
            emitIload(0)
            emitOp(0xAC)
            mark(targetZero)
            emitIconst(777)
            emitOp(0xAC)
        }
        methods.add(
            JvmClassFileWriter.MethodSpec(
                JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_STATIC,
                "testIincAndWideIfeq",
                "(I)I",
                extraEmitter.buildCodeAttributeBytes()
            )
        )
        val genWrapperEmitter = JvmMethodCodeEmitter(
            ownerInternal,
            "genWrap",
            "()Lcom/nexustools/jitdynamo/jvm/JvmGenerator;",
            true,
            cp
        ).apply {
            emitGeneratorWrapperAndStep(genTargetFn, "step") // omits default hasCapturesParam
        }
        expect(genWrapperEmitter.buildCodeAttributeBytes().isNotEmpty()).toBe(true)

        val classBytes = JvmClassFileWriter().assembleClassFile(
            constantPool = cp,
            accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_SUPER,
            thisInternalName = ownerInternal,
            superInternalName = "java/lang/Object",
            interfaces = emptyList(),
            fields = emptyList(),
            methods = methods,
            sourceFile = "GapEmitterExtra.kt"
        )
        DynamoClassLoader().use { loader ->
            val cls = loader.defineAll(mapOf("com.example.verify.GapEmitterExtra" to classBytes)).values.first()
            val m = cls.getMethod("testIincAndWideIfeq", Int::class.javaPrimitiveType)
            expect(m.invoke(null, -1)).toBe(777)
            expect(m.invoke(null, 5)).toBe(6)
        }
    }

    it("testClassWriterShapeAncestryCollisionsAndCustomClassLoader") {
        // Default constantPoolsByFnId parameter in EmittedModuleClasses
        val emptyEmitted = JvmClassFileWriter.EmittedModuleClasses(emptyMap(), emptyList(), null)
        expect(emptyEmitted.constantPoolsByFnId.isEmpty()).toBe(true)

        val customLoader = object : ClassLoader(null) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "java.util.ArrayList") {
                    throw LinkageError("simulated linkage error")
                }
                throw ClassNotFoundException(name)
            }
        }

        val nsFn = DynamoIrBuilder("nsFn", "nsFn", returnType = DynamoType.I64).apply {
            createBlock("entry"); val r = allocReg(DynamoType.I64); constI64(r, 12L); ret(r)
        }.build()
        val refFn = DynamoIrBuilder(
            id = "refFn",
            name = "refFn",
            params = listOf(DynamoParamDecl("arr", DynamoType.Ref("java.util.ArrayList"))),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val arr = allocReg(DynamoType.Ref("java.util.ArrayList"))
            val badCase = allocReg(DynamoType.Ref("com.nexustools.jitdynamo.jvm.jvmmethodcodeemitter"))
            loadParam(arr, 0)
            constNull(badCase)
            ret(arr)
        }.build()

        val mod = DynamoModule(
            name = "CwmMod",
            packageName = "com.example.cwm",
            classes = listOf(
                DynamoClassDecl(name = "ColNs\$Namespace", packageName = "ColNs"),
                DynamoClassDecl(name = "MidMod", packageName = "com.example.cwm"),
                DynamoClassDecl(name = "BaseModMid", packageName = "com.example.cwm", superClass = "com.example.cwm.MidMod"),
                DynamoClassDecl(name = "SubModMid", packageName = "com.example.cwm", superClass = "com.example.cwm.BaseModMid"),
                DynamoClassDecl(name = "BaseModObj", packageName = "com.example.cwm", superClass = "java/lang/Object"),
                DynamoClassDecl(name = "SubModObj", packageName = "com.example.cwm", superClass = "com.example.cwm.BaseModObj"),
                DynamoClassDecl(name = "BaseExtArrayList", packageName = "com.example.cwm", superClass = "java/util/ArrayList"),
                DynamoClassDecl(name = "SubExtArrayList", packageName = "com.example.cwm", superClass = "com.example.cwm.BaseExtArrayList"),
                DynamoClassDecl(
                    name = "BaseExtShape",
                    packageName = "com.example.cwm",
                    superClass = "com/nexustools/jitdynamo/jvm/GapDynamicShape"
                ),
                DynamoClassDecl(name = "SubExtShape", packageName = "com.example.cwm", superClass = "com.example.cwm.BaseExtShape"),
                DynamoClassDecl(name = "BaseMissingExt", packageName = "com.example.cwm", superClass = "com/example/NoSuchParent"),
                DynamoClassDecl(name = "SubMissingExt", packageName = "com.example.cwm", superClass = "com.example.cwm.BaseMissingExt"),
                DynamoClassDecl(
                    name = "BadCaseSuper",
                    packageName = "com.example.cwm",
                    superClass = "com/nexustools/jitdynamo/jvm/jvmclassfilewriter"
                )
            ),
            namespaces = listOf(DynamoNamespaceDecl(name = "ColNs", functions = listOf(nsFn))),
            functions = listOf(refFn)
        )
        val emitted = JvmClassFileWriter().emitModule(mod, parentClassLoader = customLoader)
        expect("ColNs.ColNs\$Namespace\$1" in emitted.classBytes).toBe(true)

        // Cyclic module superclass in tryRegion catchTypeFqn -> isKnownThrowableInternalName returns null after cycle check
        val cycleTryFn = DynamoIrBuilder("cycleTry", "cycleTry", returnType = DynamoType.I64).apply {
            val entry = createBlock("entry")
            val catchB = createBlock("catchB")
            val r = allocReg(DynamoType.I64)
            val ex = allocReg(DynamoType.Dynamic)
            switchToBlock(entry); constI64(r, 1L); ret(r)
            switchToBlock(catchB); catchException(ex); constI64(r, 2L); ret(r)
            addTryRegion(entry, entry, catchB, catchReg = ex, catchTypeFqn = "com.example.cyc.CycleA")
        }.build()
        val cycleMod = DynamoModule(
            name = "CycleMod",
            packageName = "com.example.cyc",
            classes = listOf(
                DynamoClassDecl(name = "CycleA", packageName = "com.example.cyc", superClass = "com.example.cyc.CycleB"),
                DynamoClassDecl(name = "CycleB", packageName = "com.example.cyc", superClass = "com.example.cyc.CycleA")
            ),
            functions = listOf(cycleTryFn)
        )
        val cycleEmitted = JvmClassFileWriter().emitModule(cycleMod)
        expect(cycleEmitted.classBytes.isNotEmpty()).toBe(true)
    }

    it("testStackMapGeneratorEdgeCasesAndErrorPaths") {
        fun u2Hi(v: Int): Byte = ((v ushr 8) and 0xFF).toByte()
        fun u2Lo(v: Int): Byte = (v and 0xFF).toByte()

        // aaload on non-array Object and non-Object (Integer), invokespecial <init> on Object,
        // newarray unknown atype, anewarray/checkcast non-ClassRef, ldc Entry.Utf8, invalid field descriptor
        val cp = JvmConstantPoolBuilder()
        val utf8Cp = cp.addUtf8("notAClassOrConst")
        val initRef = cp.addMethodref("java/lang/Object", "<init>", "()V")
        val badFieldDescRef = cp.addFieldref("java/lang/Object", "f", "X")

        val genObj = JvmStackMapFrameGenerator("com/example/Sm", "m1", "(Ljava/lang/Object;)V", true, cp)
        genObj.analyze(
            byteArrayOf(
                0x2A, // aload_0
                0x03, // iconst_0
                0x32, // aaload (arrType = Object("java/lang/Object"))
                0x57, // pop
                0x2A, // aload_0
                0xB7.toByte(), u2Hi(initRef), u2Lo(initRef), // invokespecial <init> on Object receiver
                0x2A, // aload_0
                0xB4.toByte(), u2Hi(badFieldDescRef), u2Lo(badFieldDescRef), // getfield desc="X"
                0x57, // pop
                0xB1.toByte() // return
            ),
            emptyList()
        )

        val genMisc = JvmStackMapFrameGenerator("com/example/Sm", "m2", "()V", true, cp)
        genMisc.analyze(
            byteArrayOf(
                0x03, 0x03, 0x32, 0x57, // iconst_0, iconst_0, aaload (arrType = Integer), pop
                0x04, 0xBC.toByte(), 0x00, 0x57, // iconst_1, newarray 0 (unknown atype), pop
                0x04, 0xBD.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0x57, // anewarray non-ClassRef, pop
                0x01, 0xC0.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0x57, // checkcast non-ClassRef, pop
                0x12, utf8Cp.toByte(), 0x57, // ldc Entry.Utf8, pop
                0xB1.toByte()
            ),
            emptyList()
        )

        // Missing Fieldref / Methodref / InvokeDynamic / Class errors
        expect {
            genMisc.analyze(byteArrayOf(0xB2.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0x57, 0xB1.toByte()), emptyList())
        }.toThrow(IllegalStateException::class)
        expect {
            genObj.analyze(byteArrayOf(0x2A, 0xB4.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0x57, 0xB1.toByte()), emptyList())
        }.toThrow(IllegalStateException::class)
        expect {
            genObj.analyze(byteArrayOf(0x2A, 0xB6.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0xB1.toByte()), emptyList())
        }.toThrow(IllegalStateException::class)
        expect {
            genMisc.analyze(byteArrayOf(0xBA.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0x00, 0x00, 0xB1.toByte()), emptyList())
        }.toThrow(IllegalStateException::class)
        expect {
            genMisc.analyze(byteArrayOf(0xBB.toByte(), u2Hi(utf8Cp), u2Lo(utf8Cp), 0x57, 0xB1.toByte()), emptyList())
        }.toThrow(IllegalStateException::class)

        // loadClassOrNull ClassNotFoundException & LinkageError paths during object frame merge
        val mergeCp = JvmConstantPoolBuilder()
        val mergeEmitter = JvmMethodCodeEmitter("com/example/SmMerge", "m", "(Z)V", true, mergeCp).apply {
            val br1 = newLabel(); val join1 = newLabel()
            val br2 = newLabel(); val join2 = newLabel()
            emitIload(0); emitIfeq(br1)
            emitAconstNull(); emitCheckcast("java/lang/IllegalArgumentException"); emitGoto(join1)
            mark(br1)
            emitAconstNull(); emitCheckcast("java/lang/IllegalStateException")
            mark(join1)
            emitOp(0x57)

            emitIload(0); emitIfeq(br2)
            emitAconstNull(); emitCheckcast("com/nexustools/jitdynamo/jvm/jvmstackmapframegenerator"); emitGoto(join2)
            mark(br2)
            emitAconstNull(); emitCheckcast("java/lang/String")
            mark(join2)
            emitOp(0x57)
            emitOp(0xB1)
        }
        val smLoader = object : ClassLoader(null) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "java.lang.IllegalStateException") {
                    throw LinkageError("simulated linkage error")
                }
                throw ClassNotFoundException(name)
            }
        }
        val fakeAttr = mergeEmitter.buildCodeAttributeBytes()
        val rawLen = ((fakeAttr[4].toInt() and 0xFF) shl 24) or ((fakeAttr[5].toInt() and 0xFF) shl 16) or ((fakeAttr[6].toInt() and 0xFF) shl 8) or (fakeAttr[7].toInt() and 0xFF)
        val rawCode = fakeAttr.copyOfRange(8, 8 + rawLen)
        val smRes = JvmStackMapFrameGenerator(
            ownerInternalName = "com/example/SmMerge",
            methodName = "m",
            methodDescriptor = "(Z)V",
            isStatic = true,
            constantPool = mergeCp,
            parentClassLoader = smLoader
        ).analyze(rawCode, emptyList())
        expect(smRes.frames.isNotEmpty()).toBe(true)
    }
}
