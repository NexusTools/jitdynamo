package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.io.StringWriter
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import javax.tools.ToolProvider

private class CoverageJvmTestHooks : DynamoRuntimeHooks {
    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? =
        DynamoValueCodec.toLong(left) + DynamoValueCodec.toLong(right)
    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = left == right
    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = value
    override fun dynamicConcat(left: Any?, right: Any?): Any? = "$left$right"
    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)
    override fun typeOf(value: Any?): String = "object"
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
    override fun cast(value: Any?, targetType: DynamoType): Any? = DynamoValueCodec.coerceToType(value, targetType)
    override fun getProperty(target: Any?, name: String): Any? = when (target) {
        is DynamoShapeObject -> target.resolveDynamoSlot(name).let { if (it >= 0) target.readDynamoSlot(it) else null }
        is Map<*, *> -> target[name]
        else -> null
    }
    @Suppress("UNCHECKED_CAST")
    override fun setProperty(target: Any?, name: String, value: Any?) {
        when (target) {
            is DynamoShapeObject -> { val s = target.resolveDynamoSlot(name); if (s >= 0) target.writeDynamoSlot(s, value) }
            is MutableMap<*, *> -> (target as MutableMap<String, Any?>)[name] = value
        }
    }
    override fun deleteProperty(target: Any?, name: String): Boolean = false
    override fun getIndex(target: Any?, index: Any?): Any? = null
    override fun setIndex(target: Any?, index: Any?, value: Any?) = Unit
    override fun deleteIndex(target: Any?, index: Any?): Boolean = false
    override fun getStatic(ownerAndMember: String): Any? = null
    override fun setStatic(ownerAndMember: String, value: Any?) = Unit
    override fun callDirect(functionName: String, args: Array<Any?>): Any? = null
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? = null
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = null
    override fun construct(callee: Any?, args: Array<Any?>): Any? = Unit
    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>()
    override fun newArray(elements: Array<Any?>): Any = elements.toList()
    override fun newInstance(className: String, args: Array<Any?>): Any = Unit
    override fun createClosure(function: DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any = executor
    override fun allocCell(initialValue: Any?): Any = arrayOf(initialValue)
    override fun loadCell(cell: Any?): Any? = (cell as? Array<*>)?.get(0)
    @Suppress("UNCHECKED_CAST")
    override fun storeCell(cell: Any?, value: Any?) { (cell as Array<Any?>)[0] = value }
    override fun loadEnv(name: String): Any? = null
    override fun storeEnv(name: String, value: Any?) = Unit
    override fun defineEnv(name: String, value: Any?) = Unit
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: DynamoException(value)
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = value
}

@JestSuite
val classWrapperCoverageJvmSuite = jestSuite("ClassWrapperCoverageJvmTest") {
    fun echoMethod(id: String, name: String, type: DynamoType): DynamoMethodDecl {
        val fn = DynamoIrBuilder(
            id = id,
            name = name,
            params = listOf(DynamoParamDecl("v", type)),
            returnType = type
        ).apply {
            createBlock("entry")
            val r0 = allocReg(type)
            loadParam(r0, 0)
            ret(r0)
        }.build()
        return DynamoMethodDecl(name, function = fn)
    }

    it("jvmClassWrapperFactoryHandlesAllPrimitiveTypesCachingAndErrorGuards") {
        val voidFn = DynamoIrBuilder("AllTypes_pingVoid", "pingVoid", returnType = DynamoType.Void).apply {
            createBlock("entry")
            retVoid()
        }.build()

        val clsDecl = DynamoClassDecl(
            name = "AllTypesImpl",
            packageName = "com.example.prim",
            fields = listOf(
                DynamoFieldDecl("flag", DynamoType.Bool, DynamoVisibility.PUBLIC, initialValue = true, hasExplicitInitializer = true),
                DynamoFieldDecl("num", DynamoType.I32, DynamoVisibility.PUBLIC, initialValue = 42, hasExplicitInitializer = true),
                DynamoFieldDecl("ratio", DynamoType.F64, DynamoVisibility.PUBLIC, initialValue = 3.5, hasExplicitInitializer = true),
                DynamoFieldDecl("tag", DynamoType.Str, DynamoVisibility.PUBLIC, initialValue = "init", hasExplicitInitializer = true)
            ),
            methods = listOf(
                echoMethod("AllTypes_echoBool", "echoBool", DynamoType.Bool),
                echoMethod("AllTypes_echoByte", "echoByte", DynamoType.I32),
                echoMethod("AllTypes_echoShort", "echoShort", DynamoType.I32),
                echoMethod("AllTypes_echoChar", "echoChar", DynamoType.I32),
                echoMethod("AllTypes_echoInt", "echoInt", DynamoType.I32),
                echoMethod("AllTypes_echoLong", "echoLong", DynamoType.I64),
                echoMethod("AllTypes_echoFloat", "echoFloat", DynamoType.F64),
                echoMethod("AllTypes_echoDouble", "echoDouble", DynamoType.F64),
                echoMethod("AllTypes_echoString", "echoString", DynamoType.Str),
                echoMethod("AllTypes_echoAny", "echoAny", DynamoType.Dynamic),
                DynamoMethodDecl("pingVoid", function = voidFn)
            )
        )

        val module = DynamoModule(
            name = "AllTypesMod",
            packageName = "com.example.prim",
            classes = listOf(clsDecl)
        )

        val hooks = CoverageJvmTestHooks()
        val controller = DynamoClassController(module, hooks, DynamoExecutionTier.JVM_BYTECODE)
        val factory = JvmClassWrapperFactory()

        val c1 = factory.getOrGenerateWrapperClass(AllPrimitivesProxy::class.java)
        val c2 = factory.getOrGenerateWrapperClass(AllPrimitivesProxy::class.java)
        expect(c2).toBe(c1)

        expect {
            factory.getOrGenerateWrapperClass(FinalRejectedClass::class.java)
        }.toThrow(IllegalArgumentException::class)
        expect {
            factory.getOrGenerateWrapperClass(PrivateCtorClass::class.java)
        }.toThrow(IllegalArgumentException::class)

        val proxy = factory.wrapInterfaceOrClass(AllPrimitivesProxy::class.java, controller, clsDecl)
        expect(proxy.echoBool(true)).toBe(true)
        expect(proxy.echoBool(false)).toBe(false)
        expect(proxy.echoByte(7.toByte())).toBe(7.toByte())
        expect(proxy.echoShort(1234.toShort())).toBe(1234.toShort())
        expect(proxy.echoChar('Z')).toBe('Z')
        expect(proxy.echoInt(99999)).toBe(99999)
        expect(proxy.echoLong(1234567890123L)).toBe(1234567890123L)
        expect(proxy.echoFloat(2.5f)).toBe(2.5f)
        expect(proxy.echoDouble(9.75)).toBe(9.75)
        expect(proxy.echoString("hello")).toBe("hello")
        expect(proxy.echoAny("dyn")).toBe("dyn")
        proxy.pingVoid()

        val handle = controller.createInstanceHandle("AllTypesImpl")
        controller.invokeConstructor(handle, "AllTypesImpl")
        expect(handle.readProperty("num")).toBe(42)
        handle.writeProperty("num", 88)
        expect(handle.readProperty("num")).toBe(88)
        handle.writeProperty("flag", false)
        expect(handle.readProperty("flag")).toBe(false)
        handle.writeProperty("ratio", 7.25)
        expect(handle.readProperty("ratio")).toBe(7.25)
        handle.writeProperty("tag", "updated")
        expect(handle.readProperty("tag")).toBe("updated")

        controller.switchTier(DynamoExecutionTier.INTERPRETER)
        expect(controller.invokeMethod(handle, "echoInt", arrayOf(88))).toBe(88)
        expect(controller.exportJvmClassBytes()).toEqual(emptyMap<String, ByteArray>())

        controller.switchTier(DynamoExecutionTier.JVM_JAVAC)
        expect(controller.currentTier).toBe(DynamoExecutionTier.JVM_JAVAC)
        expect(controller.exportJvmClassBytes().isNotEmpty()).toBe(true)
        expect(controller.invokeMethod(handle, "echoInt", arrayOf(99))).toBe(99)
    }

    it("compiledBackedJavaWrappersCompileAndRunForUnitEnumsStaticMethodsAndModuleClass") {
        val unitEnum = DynamoEnumDecl(
            name = "Mode",
            packageName = "com.example.fulljava",
            entries = listOf(DynamoEnumEntryDecl("FAST"), DynamoEnumEntryDecl("SLOW")),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "defaultLabel",
                    function = DynamoIrBuilder("Mode_defaultLabel", "defaultLabel", returnType = DynamoType.Str).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.Str)
                        constStr(r0, "FAST")
                        ret(r0)
                    }.build()
                )
            )
        )

        val noCtorCls = DynamoClassDecl(
            name = "Settings",
            packageName = "com.example.fulljava",
            fields = listOf(
                DynamoFieldDecl("enabled", DynamoType.Bool, DynamoVisibility.PUBLIC, initialValue = true, hasExplicitInitializer = true),
                DynamoFieldDecl("count", DynamoType.I32, DynamoVisibility.PUBLIC, initialValue = 5, hasExplicitInitializer = true)
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "reset",
                    function = DynamoIrBuilder("Settings_reset", "reset", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.fulljava.Settings"))
                        val rZero = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        constI32(rZero, 0)
                        setField(rThis, "count", rZero)
                        retVoid()
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "tag",
                    function = DynamoIrBuilder("Settings_tag", "tag", returnType = DynamoType.Str).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.Str)
                        constStr(r0, "cfg")
                        ret(r0)
                    }.build()
                )
            )
        )

        val initFn = DynamoIrBuilder("__init", "__init", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            constI64(r0, 777L)
            ret(r0)
        }.build()

        val topFn = DynamoIrBuilder(
            "addTwo",
            "addTwo",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I32)
            val r1 = allocReg(DynamoType.I32)
            val r2 = allocReg(DynamoType.I32)
            loadParam(r0, 0)
            loadParam(r1, 1)
            addI64(r2, r0, r1)
            ret(r2)
        }.build()

        val module = DynamoModule(
            name = "FullJava",
            packageName = "com.example.fulljava",
            enums = listOf(unitEnum),
            classes = listOf(noCtorCls),
            functions = listOf(topFn),
            topLevelInit = initFn,
            constants = mapOf("APP_ID" to 101)
        )

        val hooks = CoverageJvmTestHooks()
        val controller = DynamoClassController(module, hooks, DynamoExecutionTier.JVM_BYTECODE)
        val javaSources = JavaClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)

        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()
        val tmpDir = Files.createTempDirectory("jitdynamo-wrapper-cov").toFile()
        try {
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val files = javaSources.map { (rel, src) ->
                File(srcDir, rel).apply {
                    parentFile?.mkdirs()
                    writeText(src, Charsets.UTF_8)
                }
            }
            val diag = StringWriter()
            compiler.getStandardFileManager(null, null, Charsets.UTF_8).use { fm ->
                val units = fm.getJavaFileObjectsFromFiles(files)
                val opts = listOf("--release", "11", "-classpath", System.getProperty("java.class.path"), "-d", outDir.absolutePath)
                expect(compiler.getTask(diag, fm, null, opts, null, units).call() == true).toBe(true)
            }

            URLClassLoader(arrayOf(outDir.toURI().toURL()), CoverageJvmTestHooks::class.java.classLoader).use { loader ->
                val modeCls = loader.loadClass("com.example.fulljava.Mode")
                expect((modeCls.getMethod("from", String::class.java).invoke(null, "SLOW") as Enum<*>).name).toBe("SLOW")
                expect(modeCls.getMethod("tryFrom", String::class.java).invoke(null, "MISSING")).toBeNull()
                expect(modeCls.getMethod("defaultLabel", DynamoClassController::class.java).invoke(null, controller)).toBe("FAST")

                val settingsCls = loader.loadClass("com.example.fulljava.Settings")
                val settings = settingsCls.getConstructor(DynamoClassController::class.java).newInstance(controller)
                expect(settingsCls.getMethod("getDynamoController").invoke(settings)).toBe(controller)
                expect(settingsCls.getMethod("getDynamoHandle").invoke(settings)).toBeNotNull()
                expect(settingsCls.getMethod("getEnabled").invoke(settings)).toBe(true)
                settingsCls.getMethod("setCount", Int::class.javaPrimitiveType).invoke(settings, 19)
                expect(settingsCls.getMethod("getCount").invoke(settings)).toBe(19)
                settingsCls.getMethod("reset").invoke(settings)
                expect(settingsCls.getMethod("getCount").invoke(settings)).toBe(0)
                expect(settingsCls.getMethod("tag", DynamoClassController::class.java).invoke(null, controller)).toBe("cfg")

                val modCls = loader.loadClass("com.example.fulljava.FullJavaModule")
                expect(modCls.getMethod("topLevelInit", DynamoClassController::class.java).invoke(null, controller)).toBe(777L)
                expect(
                    modCls.getMethod("addTwo", DynamoClassController::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        .invoke(null, controller, 4, 7)
                ).toBe(11)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("wave2JavaWrappersCompileWithJavacAndVerifyZeroControllerMultiTenantInheritanceAndNamespaces") {
        val baseCls = DynamoClassDecl(
            name = "BaseEntity",
            packageName = "com.example.w2jvm",
            fields = listOf(DynamoFieldDecl("id", DynamoType.Str, DynamoVisibility.PUBLIC, initialValue = "init")),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("BaseEntity_init", "<init>", listOf(DynamoParamDecl("id", DynamoType.Str)), DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.w2jvm.BaseEntity"))
                        val rId = allocReg(DynamoType.Str)
                        loadThis(rThis)
                        loadParam(rId, 0)
                        setField(rThis, "id", rId)
                        retVoid()
                    }.build()
                )
            )
        )

        val propGetter = DynamoIrBuilder("Widget_getScaled", "Widget_getScaled", returnType = DynamoType.I32).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Ref("com.example.w2jvm.Widget"))
            val rRaw = allocReg(DynamoType.I32)
            val rTen = allocReg(DynamoType.I32)
            val rRes = allocReg(DynamoType.I32)
            loadThis(rThis)
            getField(rRaw, rThis, "rawCount")
            constI32(rTen, 10)
            mulI64(rRes, rRaw, rTen)
            ret(rRes)
        }.build()

        val propSetter = DynamoIrBuilder("Widget_setScaled", "Widget_setScaled", listOf(DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Ref("com.example.w2jvm.Widget"))
            val rV = allocReg(DynamoType.I32)
            loadThis(rThis)
            loadParam(rV, 0)
            setField(rThis, "rawCount", rV)
            retVoid()
        }.build()

        val widgetCls = DynamoClassDecl(
            name = "Widget",
            packageName = "com.example.w2jvm",
            superClass = "com.example.w2jvm.BaseEntity",
            fields = listOf(
                DynamoFieldDecl("rawCount", DynamoType.I32, initialValue = 2, hasExplicitInitializer = true),
                DynamoFieldDecl(
                    name = "scaled",
                    type = DynamoType.I32,
                    getterFunctionId = "Widget_getScaled",
                    setterFunctionId = "Widget_setScaled"
                )
            ),
            staticFields = listOf(
                DynamoFieldDecl("globalCounter", DynamoType.I32, initialValue = 100, hasExplicitInitializer = true)
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    superArgCount = 1,
                    function = DynamoIrBuilder(
                        "Widget_init",
                        "<init>",
                        listOf(
                            DynamoParamDecl("id", DynamoType.Str),
                            DynamoParamDecl("raw", DynamoType.I32, defaultValue = 3, hasDefaultValue = true)
                        ),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.w2jvm.Widget"))
                        val rId = allocReg(DynamoType.Str)
                        val rRaw = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        loadParam(rId, 0)
                        loadParam(rRaw, 1)
                        setField(rThis, "id", rId)
                        setField(rThis, "rawCount", rRaw)
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "computeAsync",
                    function = DynamoIrBuilder("Widget_computeAsync", "computeAsync", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32, isAsync = true).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.w2jvm.Widget"))
                        val rX = allocReg(DynamoType.I32)
                        val rRaw = allocReg(DynamoType.I32)
                        val rSum = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        loadParam(rX, 0)
                        getField(rRaw, rThis, "rawCount")
                        addI64(rSum, rX, rRaw)
                        ret(rSum)
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "joinAll",
                    function = DynamoIrBuilder(
                        "Widget_joinAll",
                        "joinAll",
                        listOf(DynamoParamDecl("parts", DynamoType.ArrayOf(DynamoType.Str), isVariadic = true)),
                        DynamoType.I32
                    ).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I32)
                        constI32(r, 7)
                        ret(r)
                    }.build()
                )
            )
        )

        val statusEnum = DynamoEnumDecl(
            name = "Status",
            packageName = "com.example.w2jvm",
            constants = mapOf("KIND" to "status"),
            entries = listOf(DynamoEnumEntryDecl("READY"), DynamoEnumEntryDecl("DONE")),
            methods = listOf(
                DynamoMethodDecl(
                    "code",
                    function = DynamoIrBuilder("Status_code", "code", returnType = DynamoType.I32).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I32)
                        constI32(r, 200)
                        ret(r)
                    }.build()
                )
            )
        )

        val ns = DynamoNamespaceDecl(
            name = "Org",
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "Math",
                    functions = listOf(
                        DynamoIrBuilder(
                            "Org_Math_addBias",
                            "addBias",
                            listOf(DynamoParamDecl("x", DynamoType.I32), DynamoParamDecl("bias", DynamoType.I32, defaultValue = 5, hasDefaultValue = true)),
                            DynamoType.I32
                        ).apply {
                            createBlock("entry")
                            val rX = allocReg(DynamoType.I32)
                            val rB = allocReg(DynamoType.I32)
                            val rS = allocReg(DynamoType.I32)
                            loadParam(rX, 0)
                            loadParam(rB, 1)
                            addI64(rS, rX, rB)
                            ret(rS)
                        }.build()
                    )
                )
            )
        )

        val topAdd = DynamoIrBuilder("w2TopAdd", "w2TopAdd", listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)), DynamoType.I32).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I32)
            val r1 = allocReg(DynamoType.I32)
            val r2 = allocReg(DynamoType.I32)
            loadParam(r0, 0)
            loadParam(r1, 1)
            addI64(r2, r0, r1)
            ret(r2)
        }.build()

        val module = DynamoModule(
            name = "Wave2Lib",
            packageName = "com.example.w2jvm",
            classes = listOf(baseCls, widgetCls),
            enums = listOf(statusEnum),
            functions = listOf(topAdd, propGetter, propSetter),
            namespaces = listOf(ns)
        )

        val javaSources = JavaClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/example/w2jvm/Wave2LibRuntime.java" in javaSources).toBe(true)

        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()
        val tmpDir = Files.createTempDirectory("jitdynamo-w2-wrapper-jvm").toFile()
        try {
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val files = javaSources.map { (rel, src) ->
                File(srcDir, rel).apply {
                    parentFile?.mkdirs()
                    writeText(src, Charsets.UTF_8)
                }
            }
            val diag = StringWriter()
            compiler.getStandardFileManager(null, null, Charsets.UTF_8).use { fm ->
                val units = fm.getJavaFileObjectsFromFiles(files)
                val opts = listOf("--release", "11", "-classpath", System.getProperty("java.class.path"), "-d", outDir.absolutePath)
                expect(compiler.getTask(diag, fm, null, opts, null, units).call() == true).toBe(true)
            }

            URLClassLoader(arrayOf(outDir.toURI().toURL()), CoverageJvmTestHooks::class.java.classLoader).use { loader ->
                val runtimeCls = loader.loadClass("com.example.w2jvm.Wave2LibRuntime")
                val tenantA = runtimeCls.getConstructor(DynamoRuntimeHooks::class.java, DynamoExecutionTier::class.java)
                    .newInstance(DynamoDefaultRuntimeHooks(), DynamoExecutionTier.JVM_BYTECODE)
                val tenantB = runtimeCls.getConstructor(DynamoRuntimeHooks::class.java, DynamoExecutionTier::class.java)
                    .newInstance(DynamoDefaultRuntimeHooks(), DynamoExecutionTier.INTERPRETER)

                val widgetClsLoaded = loader.loadClass("com.example.w2jvm.Widget")
                val wDefault = widgetClsLoaded.getConstructor(String::class.java).newInstance("w0")
                expect(widgetClsLoaded.getMethod("getRawCount").invoke(wDefault)).toBe(3)
                expect(widgetClsLoaded.getMethod("getScaled").invoke(wDefault)).toBe(30)
                widgetClsLoaded.getMethod("setScaled", Int::class.javaPrimitiveType).invoke(wDefault, 6)
                expect(widgetClsLoaded.getMethod("getScaled").invoke(wDefault)).toBe(60)

                @Suppress("UNCHECKED_CAST")
                val fut = widgetClsLoaded.getMethod("computeAsync", Int::class.javaPrimitiveType).invoke(wDefault, 4) as CompletableFuture<Int>
                expect(fut.get()).toBe(10)

                widgetClsLoaded.getMethod("setGlobalCounter", runtimeCls, Int::class.javaPrimitiveType).invoke(null, tenantA, 222)
                widgetClsLoaded.getMethod("setGlobalCounter", runtimeCls, Int::class.javaPrimitiveType).invoke(null, tenantB, 333)
                expect(widgetClsLoaded.getMethod("getGlobalCounter", runtimeCls).invoke(null, tenantA)).toBe(222)
                expect(widgetClsLoaded.getMethod("getGlobalCounter", runtimeCls).invoke(null, tenantB)).toBe(333)
                expect(widgetClsLoaded.getMethod("getGlobalCounter").invoke(null)).toBe(100)

                expect(widgetClsLoaded.getMethod("joinAll", Array<String>::class.java).invoke(null, arrayOf("a", "b"))).toBe(7)

                val modCls = loader.loadClass("com.example.w2jvm.Wave2LibModule")
                expect(modCls.getMethod("w2TopAdd", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 8, 7)).toBe(15)
                expect(modCls.getMethod("w2TopAdd", runtimeCls, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, tenantB, 8, 7)).toBe(15)

                val statusCls = loader.loadClass("com.example.w2jvm.Status")
                val readyConst = statusCls.enumConstants[0]
                expect(statusCls.getMethod("code").invoke(readyConst)).toBe(200)
                expect(statusCls.getField("KIND").get(null)).toBe("status")

                val mathNsCls = loader.loadClass("com.example.w2jvm.Org\$Math")
                expect(mathNsCls.getMethod("addBias", Int::class.javaPrimitiveType).invoke(null, 7)).toBe(12)
                expect(mathNsCls.getMethod("addBias", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 7, 2)).toBe(9)
            }

            val ctrlMultiCtor = DynamoClassController(
                module.copy(
                    classes = listOf(
                        DynamoClassDecl(
                            name = "MultiCtor",
                            packageName = "com.example.mc",
                            fields = listOf(DynamoFieldDecl("tag", DynamoType.Str, initialValue = "")),
                            constructors = listOf(
                                DynamoConstructorDecl(
                                    function = DynamoIrBuilder("mc_str", "<init>", listOf(DynamoParamDecl("v", DynamoType.Str)), DynamoType.Void).apply {
                                        createBlock("e")
                                        val rThis = allocReg(DynamoType.Ref("com.example.mc.MultiCtor"))
                                        val rV = allocReg(DynamoType.Str)
                                        loadThis(rThis)
                                        loadParam(rV, 0)
                                        setField(rThis, "tag", rV)
                                        retVoid()
                                    }.build()
                                ),
                                DynamoConstructorDecl(
                                    function = DynamoIrBuilder("mc_int", "<init>", listOf(DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
                                        createBlock("e")
                                        val rThis = allocReg(DynamoType.Ref("com.example.mc.MultiCtor"))
                                        val rTag = allocReg(DynamoType.Str)
                                        loadThis(rThis)
                                        constStr(rTag, "int-ctor")
                                        setField(rThis, "tag", rTag)
                                        retVoid()
                                    }.build()
                                )
                            )
                        )
                    )
                ),
                DynamoDefaultRuntimeHooks(),
                DynamoExecutionTier.JVM_BYTECODE
            )
            val hStr = ctrlMultiCtor.createInstanceHandle("MultiCtor")
            ctrlMultiCtor.invokeConstructor(hStr, "MultiCtor", arrayOf("hello"))
            expect(hStr.readProperty("tag")).toBe("hello")
            val hInt = ctrlMultiCtor.createInstanceHandle("MultiCtor")
            ctrlMultiCtor.invokeConstructor(hInt, "MultiCtor", arrayOf(42))
            expect(hInt.readProperty("tag")).toBe("int-ctor")

            val enumCtrl = DynamoClassController(module, DynamoDefaultRuntimeHooks(), DynamoExecutionTier.JVM_BYTECODE)
            val eHandle = enumCtrl.createInstanceHandle("Status")
            expect(enumCtrl.invokeMethod(eHandle, "code")).toBe(200)
            enumCtrl.switchTier(DynamoExecutionTier.INTERPRETER)
            expect(enumCtrl.invokeMethod(eHandle, "code")).toBe(200)
            expect {
                enumCtrl.switchTier(DynamoExecutionTier.NATIVE_JIT)
            }.toThrow(UnsupportedOperationException::class)

            val javacCtrl = DynamoClassController(module, DynamoDefaultRuntimeHooks(), DynamoExecutionTier.JVM_JAVAC)
            expect(javacCtrl.exportJvmClassBytes().isNotEmpty()).toBe(true)
            val wHandle = javacCtrl.createInstanceHandle("Widget")
            javacCtrl.invokeConstructor(wHandle, "Widget", arrayOf("w-jv", 11))
            expect(javacCtrl.invokeMethod(wHandle, "computeAsync", arrayOf(0))).toBe(11)
            javacCtrl.switchTier(DynamoExecutionTier.INTERPRETER)
            expect(javacCtrl.invokeMethod(wHandle, "computeAsync", arrayOf(0))).toBe(11)
            expect(javacCtrl.exportJvmClassBytes().isEmpty()).toBe(true)

            expect(DynamoBackendBridge.readCompiledProperty(null, "x")).toEqual(false to null)
            expect(DynamoBackendBridge.writeCompiledProperty(null, "x", 1)).toBe(false)
            val samplePojo = object {
                @Suppress("unused")
                var label: String = "pojo"
            }
            val pojoHandle = DynamoInstanceHandle("Pojo", DynamoDefaultRuntimeHooks(), backingObject = samplePojo)
            expect(pojoHandle.readProperty("label")).toBe("pojo")
            pojoHandle.writeProperty("label", "updated")
            expect(samplePojo.label).toBe("updated")
            expect(DynamoBackendBridge.readCompiledProperty(samplePojo, "nonExistentField")).toEqual(false to null)
            expect(DynamoBackendBridge.writeCompiledProperty(samplePojo, "nonExistentField", 1)).toBe(false)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
