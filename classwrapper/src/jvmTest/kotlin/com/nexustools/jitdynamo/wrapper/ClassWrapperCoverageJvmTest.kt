package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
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
import java.io.File
import java.io.StringWriter
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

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

class ClassWrapperCoverageJvmTest {
    private fun echoMethod(id: String, name: String, type: DynamoType): DynamoMethodDecl {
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

    @Test
    fun jvmClassWrapperFactoryHandlesAllPrimitiveTypesCachingAndErrorGuards() {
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

        // Verify class generation caching and error guards
        val c1 = factory.getOrGenerateWrapperClass(AllPrimitivesProxy::class.java)
        val c2 = factory.getOrGenerateWrapperClass(AllPrimitivesProxy::class.java)
        assertSame(c1, c2)

        assertFailsWith<IllegalArgumentException> {
            factory.getOrGenerateWrapperClass(FinalRejectedClass::class.java)
        }
        assertFailsWith<IllegalArgumentException> {
            factory.getOrGenerateWrapperClass(PrivateCtorClass::class.java)
        }

        val proxy = factory.wrapInterfaceOrClass(AllPrimitivesProxy::class.java, controller, clsDecl)
        assertEquals(true, proxy.echoBool(true))
        assertEquals(false, proxy.echoBool(false))
        assertEquals(7.toByte(), proxy.echoByte(7.toByte()))
        assertEquals(1234.toShort(), proxy.echoShort(1234.toShort()))
        assertEquals('Z', proxy.echoChar('Z'))
        assertEquals(99999, proxy.echoInt(99999))
        assertEquals(1234567890123L, proxy.echoLong(1234567890123L))
        assertEquals(2.5f, proxy.echoFloat(2.5f))
        assertEquals(9.75, proxy.echoDouble(9.75))
        assertEquals("hello", proxy.echoString("hello"))
        assertEquals("dyn", proxy.echoAny("dyn"))
        proxy.pingVoid()

        // Exercise compiled-instance property read/write and INTERPRETER <-> JVM_BYTECODE sync
        val handle = controller.createInstanceHandle("AllTypesImpl")
        controller.invokeConstructor(handle, "AllTypesImpl")
        assertEquals(42, handle.readProperty("num"))
        handle.writeProperty("num", 88)
        assertEquals(88, handle.readProperty("num"))
        handle.writeProperty("flag", false)
        assertEquals(false, handle.readProperty("flag"))
        handle.writeProperty("ratio", 7.25)
        assertEquals(7.25, handle.readProperty("ratio"))
        handle.writeProperty("tag", "updated")
        assertEquals("updated", handle.readProperty("tag"))

        controller.switchTier(DynamoExecutionTier.INTERPRETER)
        assertEquals(88, controller.invokeMethod(handle, "echoInt", arrayOf(88)))
        assertEquals(emptyMap<String, ByteArray>(), controller.exportJvmClassBytes())

        controller.switchTier(DynamoExecutionTier.JVM_JAVAC)
        assertEquals(DynamoExecutionTier.JVM_JAVAC, controller.currentTier)
        assertTrue(controller.exportJvmClassBytes().isNotEmpty())
        assertEquals(99, controller.invokeMethod(handle, "echoInt", arrayOf(99)))
    }

    @Test
    fun compiledBackedJavaWrappersCompileAndRunForUnitEnumsStaticMethodsAndModuleClass() {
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
        assertNotNull(compiler)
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
                assertTrue(compiler.getTask(diag, fm, null, opts, null, units).call() == true, "javac failed:\n$diag")
            }

            URLClassLoader(arrayOf(outDir.toURI().toURL()), this::class.java.classLoader).use { loader ->
                val modeCls = loader.loadClass("com.example.fulljava.Mode")
                assertEquals("SLOW", (modeCls.getMethod("from", String::class.java).invoke(null, "SLOW") as Enum<*>).name)
                assertNull(modeCls.getMethod("tryFrom", String::class.java).invoke(null, "MISSING"))
                assertEquals("FAST", modeCls.getMethod("defaultLabel", DynamoClassController::class.java).invoke(null, controller))

                val settingsCls = loader.loadClass("com.example.fulljava.Settings")
                val settings = settingsCls.getConstructor(DynamoClassController::class.java).newInstance(controller)
                assertSame(controller, settingsCls.getMethod("getDynamoController").invoke(settings))
                assertNotNull(settingsCls.getMethod("getDynamoHandle").invoke(settings))
                assertEquals(true, settingsCls.getMethod("getEnabled").invoke(settings))
                settingsCls.getMethod("setCount", Int::class.javaPrimitiveType).invoke(settings, 19)
                assertEquals(19, settingsCls.getMethod("getCount").invoke(settings))
                settingsCls.getMethod("reset").invoke(settings)
                assertEquals(0, settingsCls.getMethod("getCount").invoke(settings))
                assertEquals("cfg", settingsCls.getMethod("tag", DynamoClassController::class.java).invoke(null, controller))

                val modCls = loader.loadClass("com.example.fulljava.FullJavaModule")
                assertEquals(777L, modCls.getMethod("topLevelInit", DynamoClassController::class.java).invoke(null, controller))
                assertEquals(
                    11,
                    modCls.getMethod("addTwo", DynamoClassController::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        .invoke(null, controller, 4, 7)
                )
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun wave2JavaWrappersCompileWithJavacAndVerifyZeroControllerMultiTenantInheritanceAndNamespaces() {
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
        assertTrue("com/example/w2jvm/Wave2LibRuntime.java" in javaSources)

        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler)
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
                assertTrue(compiler.getTask(diag, fm, null, opts, null, units).call() == true, "javac failed:\n$diag")
            }

            URLClassLoader(arrayOf(outDir.toURI().toURL()), this::class.java.classLoader).use { loader ->
                val runtimeCls = loader.loadClass("com.example.w2jvm.Wave2LibRuntime")
                val tenantA = runtimeCls.getConstructor(DynamoRuntimeHooks::class.java, DynamoExecutionTier::class.java)
                    .newInstance(DynamoDefaultRuntimeHooks(), DynamoExecutionTier.JVM_BYTECODE)
                val tenantB = runtimeCls.getConstructor(DynamoRuntimeHooks::class.java, DynamoExecutionTier::class.java)
                    .newInstance(DynamoDefaultRuntimeHooks(), DynamoExecutionTier.INTERPRETER)

                val widgetClsLoaded = loader.loadClass("com.example.w2jvm.Widget")
                // Zero-controller default overload (defaulted param raw=3 -> Widget(String))
                val wDefault = widgetClsLoaded.getConstructor(String::class.java).newInstance("w0")
                assertEquals(3, widgetClsLoaded.getMethod("getRawCount").invoke(wDefault))
                assertEquals(30, widgetClsLoaded.getMethod("getScaled").invoke(wDefault))
                widgetClsLoaded.getMethod("setScaled", Int::class.javaPrimitiveType).invoke(wDefault, 6)
                assertEquals(60, widgetClsLoaded.getMethod("getScaled").invoke(wDefault))

                // Async method returning CompletableFuture
                @Suppress("UNCHECKED_CAST")
                val fut = widgetClsLoaded.getMethod("computeAsync", Int::class.javaPrimitiveType).invoke(wDefault, 4) as CompletableFuture<Int>
                assertEquals(10, fut.get())

                // Multi-tenant isolated static fields via explicit <Lib>Runtime overloads
                widgetClsLoaded.getMethod("setGlobalCounter", runtimeCls, Int::class.javaPrimitiveType).invoke(null, tenantA, 222)
                widgetClsLoaded.getMethod("setGlobalCounter", runtimeCls, Int::class.javaPrimitiveType).invoke(null, tenantB, 333)
                assertEquals(222, widgetClsLoaded.getMethod("getGlobalCounter", runtimeCls).invoke(null, tenantA))
                assertEquals(333, widgetClsLoaded.getMethod("getGlobalCounter", runtimeCls).invoke(null, tenantB))
                assertEquals(100, widgetClsLoaded.getMethod("getGlobalCounter").invoke(null))

                // Vararg static method zero-controller
                assertEquals(7, widgetClsLoaded.getMethod("joinAll", Array<String>::class.java).invoke(null, arrayOf("a", "b")))

                // Zero-controller module function + runtime overload
                val modCls = loader.loadClass("com.example.w2jvm.Wave2LibModule")
                assertEquals(15, modCls.getMethod("w2TopAdd", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 8, 7))
                assertEquals(15, modCls.getMethod("w2TopAdd", runtimeCls, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, tenantB, 8, 7))

                // Enum instance method + constant
                val statusCls = loader.loadClass("com.example.w2jvm.Status")
                val readyConst = statusCls.enumConstants[0]
                assertEquals(200, statusCls.getMethod("code").invoke(readyConst))
                assertEquals("status", statusCls.getField("KIND").get(null))

                // Nested namespace class + default param overload
                val mathNsCls = loader.loadClass("com.example.w2jvm.Org\$Math")
                assertEquals(12, mathNsCls.getMethod("addBias", Int::class.javaPrimitiveType).invoke(null, 7))
                assertEquals(9, mathNsCls.getMethod("addBias", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 7, 2))
            }

            // Exercise JVM_JAVAC, NATIVE_JIT unsupported error, overloaded constructor scoring, and enum tier switch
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
            assertEquals("hello", hStr.readProperty("tag"))
            val hInt = ctrlMultiCtor.createInstanceHandle("MultiCtor")
            ctrlMultiCtor.invokeConstructor(hInt, "MultiCtor", arrayOf(42))
            assertEquals("int-ctor", hInt.readProperty("tag"))

            val enumCtrl = DynamoClassController(module, DynamoDefaultRuntimeHooks(), DynamoExecutionTier.JVM_BYTECODE)
            val eHandle = enumCtrl.createInstanceHandle("Status")
            assertEquals(200, enumCtrl.invokeMethod(eHandle, "code"))
            enumCtrl.switchTier(DynamoExecutionTier.INTERPRETER)
            assertEquals(200, enumCtrl.invokeMethod(eHandle, "code"))
            assertFailsWith<UnsupportedOperationException> {
                enumCtrl.switchTier(DynamoExecutionTier.NATIVE_JIT)
            }

            // Cover JVM_JAVAC tier, exportJvmClassBytes non-empty, read/writeCompiledProperty, and class JVM->INTERPRETER slot sync
            val javacCtrl = DynamoClassController(module, DynamoDefaultRuntimeHooks(), DynamoExecutionTier.JVM_JAVAC)
            assertTrue(javacCtrl.exportJvmClassBytes().isNotEmpty())
            val wHandle = javacCtrl.createInstanceHandle("Widget")
            javacCtrl.invokeConstructor(wHandle, "Widget", arrayOf("w-jv", 11))
            assertEquals(11, javacCtrl.invokeMethod(wHandle, "computeAsync", arrayOf(0)))
            // Switch regular class handle from JVM_JAVAC -> INTERPRETER (triggers syncJvmObjectToSlots!)
            javacCtrl.switchTier(DynamoExecutionTier.INTERPRETER)
            assertEquals(11, javacCtrl.invokeMethod(wHandle, "computeAsync", arrayOf(0)))
            assertTrue(javacCtrl.exportJvmClassBytes().isEmpty())

            // Direct DynamoBackendBridge property helpers & POJO backingObject
            assertEquals(false to null, DynamoBackendBridge.readCompiledProperty(null, "x"))
            assertEquals(false, DynamoBackendBridge.writeCompiledProperty(null, "x", 1))
            val samplePojo = object {
                @Suppress("unused")
                var label: String = "pojo"
            }
            val pojoHandle = DynamoInstanceHandle("Pojo", DynamoDefaultRuntimeHooks(), backingObject = samplePojo)
            assertEquals("pojo", pojoHandle.readProperty("label"))
            pojoHandle.writeProperty("label", "updated")
            assertEquals("updated", samplePojo.label)
            assertEquals(false to null, DynamoBackendBridge.readCompiledProperty(samplePojo, "nonExistentField"))
            assertEquals(false, DynamoBackendBridge.writeCompiledProperty(samplePojo, "nonExistentField", 1))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
