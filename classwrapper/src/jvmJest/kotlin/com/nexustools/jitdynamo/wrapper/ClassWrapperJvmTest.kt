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
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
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
import javax.tools.ToolProvider
import kotlin.math.pow

private class JvmTestRuntimeHooks : DynamoRuntimeHooks {
    private val env = HashMap<String, Any?>()
    private val statics = HashMap<String, Any?>()

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        if (opcode == DynamoOpcode.DYN_POW) {
            return DynamoValueCodec.toDouble(left).pow(DynamoValueCodec.toDouble(right))
        }
        val a = DynamoValueCodec.toLong(left)
        val b = DynamoValueCodec.toLong(right)
        return when (opcode) {
            DynamoOpcode.DYN_ADD -> a + b
            DynamoOpcode.DYN_SUB -> a - b
            DynamoOpcode.DYN_MUL -> a * b
            DynamoOpcode.DYN_DIV -> a / b
            DynamoOpcode.DYN_MOD -> a % b
            else -> throw UnsupportedOperationException("Unsupported op: $opcode")
        }
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> left == right
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> left != right
        DynamoOpcode.DYN_LT -> DynamoValueCodec.toDouble(left) < DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_LE -> DynamoValueCodec.toDouble(left) <= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GT -> DynamoValueCodec.toDouble(left) > DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GE -> DynamoValueCodec.toDouble(left) >= DynamoValueCodec.toDouble(right)
        else -> throw UnsupportedOperationException("Unsupported cmp: $opcode")
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_NEG -> -DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_POS -> DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_BIT_NOT -> DynamoValueCodec.toLong(value).inv()
        DynamoOpcode.DYN_NOT -> !isTruthy(value)
        else -> throw UnsupportedOperationException("Unsupported unary: $opcode")
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? =
        "${DynamoValueCodec.toStringValue(left)}${DynamoValueCodec.toStringValue(right)}"

    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    override fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> "boolean"
        is Number -> "number"
        is String -> "string"
        else -> "object"
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false

    override fun cast(value: Any?, targetType: DynamoType): Any? =
        DynamoValueCodec.coerceToType(value, targetType)

    override fun getProperty(target: Any?, name: String): Any? = when (target) {
        is DynamoShapeObject -> {
            val slot = target.resolveDynamoSlot(name)
            if (slot >= 0) target.readDynamoSlot(slot) else null
        }
        is Map<*, *> -> target[name]
        else -> null
    }

    override fun setProperty(target: Any?, name: String, value: Any?) {
        when (target) {
            is DynamoShapeObject -> {
                val slot = target.resolveDynamoSlot(name)
                if (slot >= 0) target.writeDynamoSlot(slot, value)
            }
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (target as MutableMap<String, Any?>)[name] = value
            }
        }
    }

    override fun deleteProperty(target: Any?, name: String): Boolean = false
    override fun getIndex(target: Any?, index: Any?): Any? = null
    override fun setIndex(target: Any?, index: Any?, value: Any?) = Unit
    override fun deleteIndex(target: Any?, index: Any?): Boolean = false
    override fun getStatic(ownerAndMember: String): Any? = statics[ownerAndMember]
    override fun setStatic(ownerAndMember: String, value: Any?) { statics[ownerAndMember] = value }
    override fun callDirect(functionName: String, args: Array<Any?>): Any? =
        throw UnsupportedOperationException("Unbound callDirect: $functionName")
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? =
        throw UnsupportedOperationException("Unbound callMethod: $methodName")
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? =
        throw UnsupportedOperationException("Unbound callDynamic")
    override fun construct(callee: Any?, args: Array<Any?>): Any? =
        throw UnsupportedOperationException("Unbound construct")
    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>()
    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()
    override fun newInstance(className: String, args: Array<Any?>): Any =
        throw UnsupportedOperationException("Unbound newInstance: $className")
    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = executor
    override fun allocCell(initialValue: Any?): Any = arrayOf(initialValue)
    override fun loadCell(cell: Any?): Any? = (cell as? Array<*>)?.get(0)
    @Suppress("UNCHECKED_CAST")
    override fun storeCell(cell: Any?, value: Any?) { (cell as Array<Any?>)[0] = value }
    override fun loadEnv(name: String): Any? = env[name]
    override fun storeEnv(name: String, value: Any?) { env[name] = value }
    override fun defineEnv(name: String, value: Any?) { env[name] = value }
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: DynamoException(value)
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = value
}

@JestSuite
val classWrapperJvmSuite = jestSuite("ClassWrapperJvmTest") {
    fun buildModule(multiplierScaleOffset: Long = 0L, labelSuffix: String = "!"): DynamoModule {
        val ifaceCompute = DynamoIrBuilder(
            id = "CalcApi_compute",
            name = "compute",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val calcApi = DynamoInterfaceDecl(
            name = "CalcApi",
            packageName = "com.example.generated",
            methods = listOf(DynamoMethodDecl("compute", function = ifaceCompute))
        )

        val modeEnum = DynamoEnumDecl(
            name = "CalcMode",
            packageName = "com.example.generated",
            backingType = DynamoType.I32,
            entries = listOf(
                DynamoEnumEntryDecl("NORMAL", 1),
                DynamoEnumEntryDecl("BOOST", 2)
            )
        )

        val ctorFn = DynamoIrBuilder(
            id = "Multiplier_init",
            name = "<init>",
            params = listOf(DynamoParamDecl("factor", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Dynamic)
            val rFactor = allocReg(DynamoType.I64)
            loadThis(rThis)
            loadParam(rFactor, 0)
            setField(rThis, "factor", rFactor)
            retVoid()
        }.build()

        val computeFn = DynamoIrBuilder(
            id = "Multiplier_compute",
            name = "compute",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Dynamic)
            val rX = allocReg(DynamoType.I64)
            val rFactor = allocReg(DynamoType.I64)
            val rProd = allocReg(DynamoType.I64)
            val rOffset = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            loadThis(rThis)
            loadParam(rX, 0)
            getField(rFactor, rThis, "factor")
            mulI64(rProd, rX, rFactor)
            constI64(rOffset, multiplierScaleOffset)
            addI64(rOut, rProd, rOffset)
            ret(rOut)
        }.build()

        val labelFn = DynamoIrBuilder(
            id = "Multiplier_label",
            name = "label",
            params = listOf(DynamoParamDecl("prefix", DynamoType.Str)),
            returnType = DynamoType.Str
        ).apply {
            createBlock("entry")
            val rPrefix = allocReg(DynamoType.Str)
            val rSuffix = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            loadParam(rPrefix, 0)
            constStr(rSuffix, labelSuffix)
            dynBinary(DynamoOpcode.DYN_CONCAT, rOut, rPrefix, rSuffix)
            ret(rOut)
        }.build()

        val staticDefaultFn = DynamoIrBuilder(
            id = "Multiplier_defaultFactor",
            name = "defaultFactor",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            constI64(r0, 7L)
            ret(r0)
        }.build()

        val cls = DynamoClassDecl(
            name = "Multiplier",
            packageName = "com.example.generated",
            interfaces = listOf("com.example.generated.CalcApi"),
            fields = listOf(
                DynamoFieldDecl("factor", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 1L, hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(function = ctorFn)),
            methods = listOf(
                DynamoMethodDecl("compute", function = computeFn),
                DynamoMethodDecl("label", function = labelFn)
            ),
            staticMethods = listOf(DynamoMethodDecl("defaultFactor", function = staticDefaultFn))
        )

        val topFn = DynamoIrBuilder(
            id = "combine",
            name = "combine",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            loadParam(rA, 0)
            loadParam(rB, 1)
            addI64(rSum, rA, rB)
            ret(rSum)
        }.build()

        return DynamoModule(
            name = "MathKit",
            packageName = "com.example.generated",
            interfaces = listOf(calcApi),
            enums = listOf(modeEnum),
            classes = listOf(cls),
            functions = listOf(topFn)
        )
    }

    fun compileJavaFiles(sources: Map<String, String>): ClassLoader {
        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()
        val tmpDir = Files.createTempDirectory("jitdynamo-javac-wrapper").toFile()
        val srcRoot = File(tmpDir, "src").apply { mkdirs() }
        val outRoot = File(tmpDir, "out").apply { mkdirs() }
        val javaFiles = ArrayList<File>()
        for ((relPath, code) in sources) {
            val file = File(srcRoot, relPath)
            file.parentFile?.mkdirs()
            file.writeText(code, Charsets.UTF_8)
            javaFiles.add(file)
        }
        val diagnostics = StringWriter()
        val fileManager = compiler.getStandardFileManager(null, null, Charsets.UTF_8)
        fileManager.use { fm ->
            val units = fm.getJavaFileObjectsFromFiles(javaFiles)
            val cp = System.getProperty("java.class.path")
            val options = listOf("--release", "11", "-classpath", cp, "-d", outRoot.absolutePath)
            val task = compiler.getTask(diagnostics, fm, null, options, null, units)
            val success = task.call()
            expect(success == true).toBe(true)
        }
        return URLClassLoader(arrayOf(outRoot.toURI().toURL()), JvmTestRuntimeHooks::class.java.classLoader)
    }

    it("standaloneAotJavaAndKotlinWrappersCompileAndExecute") {
        val module = buildModule(multiplierScaleOffset = 5L)

        val javaSources = JavaClassWrapperGenerator().generate(module, DynamoWrapperMode.STANDALONE_AOT)
        val loader = compileJavaFiles(javaSources)
        val multiplierCls = loader.loadClass("com.example.generated.Multiplier")
        val instance = multiplierCls.getConstructor(Long::class.javaPrimitiveType).newInstance(3L)
        val computeMethod = multiplierCls.getMethod("compute", Long::class.javaPrimitiveType)
        expect(computeMethod.invoke(instance, 10L)).toBe(35L)

        val enumCls = loader.loadClass("com.example.generated.CalcMode")
        val fromMethod = enumCls.getMethod("from", Int::class.javaPrimitiveType)
        expect((fromMethod.invoke(null, 2) as Enum<*>).name).toBe("BOOST")

        val ktStandalone = KotlinClassWrapperGenerator().generate(module, DynamoWrapperMode.STANDALONE_AOT)
        expect("com/example/generated/Multiplier.kt" in ktStandalone).toBe(true)
        expect(ktStandalone.getValue("com/example/generated/Multiplier.kt").contains("open class Multiplier")).toBe(true)
        expect(ktStandalone.getValue("com/example/generated/Multiplier.kt").contains("open fun compute(")).toBe(true)

        val ktBacked = KotlinClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)
        expect(ktBacked.getValue("com/example/generated/Multiplier.kt").contains("val dynamoController:")).toBe(true)
        expect(ktBacked.getValue("com/example/generated/Multiplier.kt").contains("val dynamoHandle:")).toBe(true)
        expect(ktBacked.getValue("com/example/generated/Multiplier.kt").contains("companion object")).toBe(true)
        for ((_, src) in ktBacked) {
            expect(src.count { it == '}' }).toBe(src.count { it == '{' })
        }
    }

    it("compiledBackedJavaWrapperCompilesExecutesAndHotReloadsLive") {
        val v1Module = buildModule(multiplierScaleOffset = 0L)
        val v2Module = buildModule(multiplierScaleOffset = 100L)
        val hooks = JvmTestRuntimeHooks()
        val controller = DynamoClassController(v1Module, hooks, DynamoExecutionTier.JVM_BYTECODE)

        val javaBackedSources = JavaClassWrapperGenerator().generate(v1Module, DynamoWrapperMode.COMPILED_BACKED)
        val loader = compileJavaFiles(javaBackedSources)
        val multiplierCls = loader.loadClass("com.example.generated.Multiplier")
        val ctor = multiplierCls.getConstructor(DynamoClassController::class.java, Long::class.javaPrimitiveType)
        val wrapper = ctor.newInstance(controller, 4L)
        val computeMethod = multiplierCls.getMethod("compute", Long::class.javaPrimitiveType)

        expect(computeMethod.invoke(wrapper, 10L)).toBe(40L)

        multiplierCls.getMethod("writeDynamicProperty", String::class.java, Any::class.java)
            .invoke(wrapper, "tag", "live-obj")
        expect(multiplierCls.getMethod("readDynamicProperty", String::class.java).invoke(wrapper, "tag")).toBe("live-obj")

        controller.hotReload(v2Module)
        expect(controller.reloadVersion).toBe(1L)
        expect(computeMethod.invoke(wrapper, 10L)).toBe(140L)
    }

    it("jvmClassWrapperFactoryGeneratesDirectBytecodeProxiesAndSupportsTierSwitchAndHotReload") {
        val v1Module = buildModule(multiplierScaleOffset = 1L, labelSuffix = " [v1]")
        val v2Module = buildModule(multiplierScaleOffset = 50L, labelSuffix = " [v2]")
        val hooks = JvmTestRuntimeHooks()
        val controller = DynamoClassController(v1Module, hooks, DynamoExecutionTier.JVM_BYTECODE)

        val exportedBytes = controller.exportJvmClassBytes()
        expect(exportedBytes.isNotEmpty()).toBe(true)
        for (bytes in exportedBytes.values) {
            expect(bytes.size > 10).toBe(true)
            expect(bytes[0]).toBe(0xCA.toByte())
            expect(bytes[1]).toBe(0xFE.toByte())
            expect(bytes[2]).toBe(0xBA.toByte())
            expect(bytes[3]).toBe(0xBE.toByte())
        }

        val moduleBeforeFail = controller.compiledModule as com.nexustools.jitdynamo.jvm.JvmCompiledModule
        expect {
            controller.switchTier(DynamoExecutionTier.NATIVE_JIT)
        }.toThrow(UnsupportedOperationException::class)
        expect(moduleBeforeFail.isClosed).toBe(false)

        val factory = JvmClassWrapperFactory()
        val clsDecl = v1Module.classes.single()

        val ifaceProxy = factory.wrapInterfaceOrClass(RuntimeCalculatorProxy::class.java, controller, clsDecl, 5L)
        val proxyBytes = factory.getGeneratedClassBytes(RuntimeCalculatorProxy::class.java)
        expect(proxyBytes).toBeNotNull()
        expect(proxyBytes!![0]).toBe(0xCA.toByte())

        expect(ifaceProxy.compute(10L)).toBe(51L)
        expect(ifaceProxy.label("hi")).toBe("hi [v1]")

        val openProxy = factory.wrapInterfaceOrClass(OpenGreeterBase::class.java, controller, clsDecl, 6L)
        expect(openProxy.compute(10L)).toBe(61L)

        controller.switchTier(DynamoExecutionTier.INTERPRETER)
        expect(controller.currentTier).toBe(DynamoExecutionTier.INTERPRETER)
        expect(ifaceProxy.compute(10L)).toBe(51L)

        controller.switchTier(DynamoExecutionTier.JVM_BYTECODE)
        expect(controller.currentTier).toBe(DynamoExecutionTier.JVM_BYTECODE)
        expect(ifaceProxy.compute(10L)).toBe(51L)

        val beforeRef = ifaceProxy
        val prevModule = controller.compiledModule as com.nexustools.jitdynamo.jvm.JvmCompiledModule
        expect(prevModule.isClosed).toBe(false)
        controller.hotReload(v2Module)
        expect(prevModule.isClosed).toBe(true)
        expect(ifaceProxy).toBe(beforeRef)
        expect(ifaceProxy.compute(10L)).toBe(100L)
        expect(ifaceProxy.label("hi")).toBe("hi [v2]")
        expect(openProxy.compute(10L)).toBe(110L)

        // Hot-loop direct MethodHandle dispatch & deterministic AutoCloseable cleanup
        for (i in 0 until 20) {
            expect(ifaceProxy.compute(i.toLong())).toBe(i.toLong() * 5L + 50L)
        }
        val activeBeforeClose = controller.compiledModule as com.nexustools.jitdynamo.jvm.JvmCompiledModule
        controller.close()
        expect(activeBeforeClose.isClosed).toBe(true)
        expect { ifaceProxy.compute(1L) }.toThrow(IllegalStateException::class)

        factory.close()
        expect {
            factory.getOrGenerateWrapperClass(RuntimeCalculatorProxy::class.java)
        }.toThrow(IllegalStateException::class)
    }
}
