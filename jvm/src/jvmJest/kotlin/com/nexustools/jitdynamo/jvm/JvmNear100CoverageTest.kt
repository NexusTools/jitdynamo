package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCallable
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.net.URLClassLoader

private open class Near100DefaultSubHooks : DynamoDefaultRuntimeHooks() {
    val externalCalls = ArrayList<String>()
    val missingNewInstances = ArrayList<String>()
    val awaitedValues = ArrayList<Any?>()
    val dynProps = HashMap<String, Any?>()

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        if (functionName == "extCall") {
            externalCalls.add(args.joinToString(","))
            return "ext:${args.firstOrNull()}"
        }
        return super.callDirect(functionName, args)
    }

    override fun newInstance(className: String, args: Array<Any?>): Any {
        missingNewInstances.add(className)
        return "fallback:$className:${args.size}"
    }

    override fun awaitValue(value: Any?): Any? {
        awaitedValues.add(value)
        return "awaited:$value"
    }

    override fun getProperty(receiver: Any?, name: String): Any? {
        if (receiver is Map<*, *>) return receiver[name]
        if (receiver is Near100Shape) {
            val slot = receiver.resolveDynamoSlot(name)
            return if (slot >= 0) receiver.readDynamoSlot(slot) else dynProps[name]
        }
        return super.getProperty(receiver, name)
    }

    override fun setProperty(receiver: Any?, name: String, value: Any?) {
        if (receiver is MutableMap<*, *>) {
            @Suppress("UNCHECKED_CAST")
            (receiver as MutableMap<Any?, Any?>)[name] = value
            return
        }
        if (receiver is Near100Shape) {
            val slot = receiver.resolveDynamoSlot(name)
            if (slot >= 0) {
                receiver.writeDynamoSlot(slot, value)
            } else {
                dynProps[name] = value
            }
            return
        }
        super.setProperty(receiver, name, value)
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        if (methodName == "dynM") {
            return "dynM:${args.firstOrNull()}"
        }
        return super.callMethod(receiver, methodName, args)
    }
}

private class Near100OverrideHooks : Near100DefaultSubHooks() {
    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        if (opcode == DynamoOpcode.DYN_ADD && left is Long && right is Long) {
            return left + right + 1000L
        }
        return super.dynamicBinary(opcode, left, right)
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        if (opcode == DynamoOpcode.DYN_EQ && left is Double && right is Double) {
            return left == right
        }
        return super.dynamicCompare(opcode, left, right)
    }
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

@JestSuite
val jvmNear100CoverageSuite = jestSuite("JvmNear100CoverageTest") {
    fun strictPolicy(): DynamoTieringPolicy = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false
    )

    it("testTypeDescriptorsClassWriterMetadataAnnotationsAndConstructors") {
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.GenericRef("[Ljava/lang/String;", emptyList()))).toBe("[Ljava/lang/String;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.GenericRef("java.util.List", emptyList()))).toBe("Ljava/util/List;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.ArrayOf(DynamoType.Void))).toBe("[Ljava/lang/Object;")
        expect(
            JvmTypeDescriptor.genericFieldSignature(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
        ).toBe("Ljava/util/Map<Ljava/lang/String;Ljava/lang/Long;>;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.Nullable(DynamoType.Void))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.Nullable(DynamoType.I32))).toBe("Ljava/lang/Integer;")
        expect(
            JvmTypeDescriptor.genericFieldSignature(
                DynamoType.Nullable(DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)))
            )
        ).toBe("Ljava/util/List<Ljava/lang/String;>;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.TypeVar("T-1!"))).toBe("TT1;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.TypeVar("---!"))).toBe("TT;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.genericFieldSignature(DynamoType.ByRef(DynamoType.I64))).toBe("Ljava/lang/Object;")
        expect(
            JvmTypeDescriptor.genericFieldSignature(DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str))
        ).toBe("Ljava/lang/Object;")
        expect(
            JvmTypeDescriptor.classGenericSignature(
                listOf("K", "V"),
                "java/lang/Object",
                listOf("java/io/Serializable", "java/lang/Cloneable")
            )
        ).toBe("<K:Ljava/lang/Object;V:Ljava/lang/Object;>Ljava/lang/Object;Ljava/io/Serializable;Ljava/lang/Cloneable;")
        expect(
            JvmTypeDescriptor.methodGenericSignature(
                listOf("T"),
                listOf(DynamoType.Void, DynamoType.TypeVar("T")),
                DynamoType.MapOf(DynamoType.Str, DynamoType.TypeVar("T"))
            )
        ).toBe("<T:Ljava/lang/Object;>(Ljava/lang/Object;TT;)Ljava/util/Map<Ljava/lang/String;TT;>;")

        val allElementAnn = DynamoAnnotation(
            fqn = "com.example.cov.AllAnn",
            arguments = linkedMapOf(
                "z" to true,
                "b" to 1.toByte(),
                "s" to 2.toShort(),
                "c" to 'A',
                "i" to 3,
                "j" to 4L,
                "f" to 1.5f,
                "d" to 2.5,
                "str" to "hello",
                "vis" to DynamoVisibility.PUBLIC,
                "clsVoid" to java.lang.Void.TYPE,
                "clsBool" to Boolean::class.javaPrimitiveType,
                "clsByte" to Byte::class.javaPrimitiveType,
                "clsShort" to Short::class.javaPrimitiveType,
                "clsChar" to Char::class.javaPrimitiveType,
                "clsInt" to Int::class.javaPrimitiveType,
                "clsLong" to Long::class.javaPrimitiveType,
                "clsFloat" to Float::class.javaPrimitiveType,
                "clsDouble" to Double::class.javaPrimitiveType,
                "clsStr" to String::class.java,
                "clsArr" to IntArray::class.java,
                "nested" to DynamoAnnotation("com.example.cov.NestedAnn", mapOf("x" to 9)),
                "listVal" to listOf("a", "b"),
                "arrVal" to arrayOf("x"),
                "intArr" to intArrayOf(1, 2),
                "longArr" to longArrayOf(3L),
                "boolArr" to booleanArrayOf(true),
                "byteArr" to byteArrayOf(7),
                "shortArr" to shortArrayOf(8),
                "floatArr" to floatArrayOf(1.25f),
                "doubleArr" to doubleArrayOf(3.75),
                "charArr" to charArrayOf('Z'),
                "fallbackNull" to null
            )
        )

        val genIface = DynamoInterfaceDecl(
            name = "GenIface",
            packageName = "com.example.cov",
            typeParameters = listOf("T"),
            superInterfaces = listOf("java.lang.Runnable"),
            constants = mapOf("IFACE_F" to 2.5f, "IFACE_TAG" to "ok"),
            methods = listOf(
                DynamoMethodDecl(
                    name = "mapVal",
                    function = DynamoFunctionDecl(
                        id = "GenIface_mapVal",
                        name = "mapVal",
                        params = listOf(DynamoParamDecl("v", DynamoType.TypeVar("T"))),
                        returnType = DynamoType.TypeVar("T"),
                        blocks = emptyList(),
                        registerCount = 0,
                        registerTypes = emptyList()
                    ),
                    modifiers = setOf(DynamoModifier.ABSTRACT)
                )
            ),
            annotations = listOf(allElementAnn)
        )

        val modIfaceCls = DynamoClassDecl(
            name = "ModifierIface",
            packageName = "com.example.cov",
            modifiers = setOf(DynamoModifier.INTERFACE)
        )

        val baseCtorFn = DynamoIrBuilder(
            id = "BaseCtor_init",
            name = "<init>",
            params = listOf(
                DynamoParamDecl("z", DynamoType.Bool),
                DynamoParamDecl("b", DynamoType.I8),
                DynamoParamDecl("u", DynamoType.U8),
                DynamoParamDecl("s", DynamoType.I16),
                DynamoParamDecl("i", DynamoType.I32),
                DynamoParamDecl("j", DynamoType.I64),
                DynamoParamDecl("f", DynamoType.F32),
                DynamoParamDecl("d", DynamoType.F64),
                DynamoParamDecl("t", DynamoType.Str)
            ),
            returnType = DynamoType.Void
        ).build()

        val baseCtorCls = DynamoClassDecl(
            name = "BaseCtor",
            packageName = "com.example.cov",
            constructors = listOf(DynamoConstructorDecl(function = baseCtorFn, superArgCount = 0)),
            fields = listOf(DynamoFieldDecl("sum", DynamoType.I64, initialValue = 11L)),
            constants = mapOf("F_VAL" to 1.25f)
        )

        val subCtorFn = baseCtorFn.copy(id = "SubCtor_init")
        val subCtorCls = DynamoClassDecl(
            name = "SubCtor",
            packageName = "com.example.cov",
            superClass = "com.example.cov.BaseCtor",
            constructors = listOf(DynamoConstructorDecl(function = subCtorFn, superArgCount = 9)),
            fields = listOf(DynamoFieldDecl("subTag", DynamoType.Str, initialValue = "sub"))
        )

        val bodyCtorFn = DynamoIrBuilder("BodyCtor_init", "<init>", returnType = DynamoType.Void).apply {
            val rThis = allocReg(DynamoType.Ref("com.example.cov.BodyCtor"))
            switchToBlock(createBlock("entry"))
            loadThis(rThis)
            retVoid()
        }.build()
        val bodyCtorCls = DynamoClassDecl(
            name = "BodyCtor",
            packageName = "com.example.cov",
            fields = listOf(DynamoFieldDecl("flag", DynamoType.Bool, initialValue = true)),
            constructors = listOf(DynamoConstructorDecl(function = bodyCtorFn, superArgCount = 0))
        )

        val clashCls1 = DynamoClassDecl("CovClash", packageName = "com.example.cov")
        val clashCls2 = DynamoClassDecl("CovClash\$Module", packageName = "com.example.cov")
        val nsClashCls = DynamoClassDecl("ns\$Namespace", packageName = "com.example.cov.sub")

        val clashFn1 = DynamoIrBuilder("f1", "op+a", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        val clashFn2 = DynamoIrBuilder("f2", "op-a", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 2L)
            ret(r)
        }.build()

        val innerNsFn = DynamoIrBuilder("innerNsFn", "innerNsFn", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 99L)
            ret(r)
        }.build()
        val nestedNs = DynamoNamespaceDecl(
            name = "ns",
            classes = listOf(DynamoClassDecl("NsCls")),
            interfaces = listOf(DynamoInterfaceDecl("NsIface")),
            enums = listOf(DynamoEnumDecl("NsEnum", entries = listOf(DynamoEnumEntryDecl("A")))),
            functions = listOf(innerNsFn)
        )
        val outerNs = DynamoNamespaceDecl(
            name = "sub",
            canonicalName = "com.example.cov.sub",
            namespaces = listOf(nestedNs),
            functions = listOf(
                DynamoIrBuilder("outerNsFn", "outerNsFn", returnType = DynamoType.I64).apply {
                    val r = allocReg(DynamoType.I64)
                    constI64(r, 42L)
                    ret(r)
                }.build()
            )
        )

        val mod = DynamoModule(
            name = "CovClash",
            packageName = "com.example.cov",
            interfaces = listOf(genIface),
            classes = listOf(modIfaceCls, baseCtorCls, subCtorCls, bodyCtorCls, clashCls1, clashCls2, nsClashCls),
            functions = listOf(clashFn1, clashFn2),
            namespaces = listOf(outerNs)
        )

        val directEmitted = JvmClassFileWriter().emitModule(mod)
        expect("com.example.cov.CovClash\$Module1" in directEmitted.classBytes.keys).toBe(true)

        val ctorEntryBlock = listOf(DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID))))
        val verifiedMod = mod.copy(
            classes = listOf(
                modIfaceCls,
                baseCtorCls.copy(constructors = listOf(DynamoConstructorDecl(function = baseCtorFn.copy(blocks = ctorEntryBlock), superArgCount = 0))),
                subCtorCls.copy(constructors = listOf(DynamoConstructorDecl(function = subCtorFn.copy(blocks = ctorEntryBlock), superArgCount = 9))),
                bodyCtorCls,
                clashCls1,
                clashCls2,
                nsClashCls
            )
        )
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)
        val compiled = engine.compileModule(verifiedMod, Near100DefaultSubHooks())
        val subCls = compiled.loadedClasses.getValue("com.example.cov.SubCtor")
        val subInst = subCls.getConstructor(
            Boolean::class.javaPrimitiveType,
            Byte::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Short::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Double::class.javaPrimitiveType,
            String::class.java
        ).newInstance(true, 1.toByte(), 2, 3.toShort(), 4, 5L, 6.5f, 7.5, "ok")
        expect(subCls.getDeclaredField("subTag").get(subInst)).toBe("sub")
        expect(compiled.loadedClasses.getValue("com.example.cov.BaseCtor").getDeclaredField("sum").get(subInst)).toBe(11L)

        val bodyCls = compiled.loadedClasses.getValue("com.example.cov.BodyCtor")
        val bodyInst = bodyCls.getConstructor().newInstance()
        expect(bodyCls.getDeclaredField("flag").get(bodyInst)).toBe(true)
        expect(compiled.invokeFunction("f1")).toBe(1L)
        expect(compiled.invokeFunction("f2")).toBe(2L)
        expect(compiled.invokeFunction("innerNsFn")).toBe(99L)
        expect(compiled.invokeFunction("outerNsFn")).toBe(42L)
        compiled.close()
    }

    it("testCompiledFunctionCapturesAndJavaSourceCompilerClasspath") {
        val hooks = Near100DefaultSubHooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)

        val capFn = DynamoIrBuilder(
            id = "withCap",
            name = "withCap",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val rCap = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            loadEnv(rCap, "base")
            addI64(rSum, rX, rCap)
            ret(rSum)
        }.build().copy(captureNames = listOf("base"), captureIsByRef = booleanArrayOf(false))

        val compiled = engine.compileModule(
            DynamoModule("CapMod", "com.example.cap", functions = listOf(capFn)),
            hooks
        )
        val fnHandle = compiled.getFunction("withCap") as JvmCompiledFunction
        expect(fnHandle.tier).toBe(DynamoExecutionTier.JVM_BYTECODE)
        expect(fnHandle.declaration.name).toBe("withCap")
        expect(fnHandle.invokeWithCaptures(arrayOf(5L), null, arrayOf(40L))).toBe(45L)

        val compiler = JvmJavaSourceCompiler()
        val src = mapOf(
            "com.example.jc.Hello" to "package com.example.jc; public class Hello { public static int v() { return 7; } }"
        )
        val prevCl = Thread.currentThread().contextClassLoader
        try {
            val outAuto = compiler.compile(src, listOf("-Xlint:none"))
            expect("com.example.jc.Hello" in outAuto).toBe(true)
            val outExplicit = compiler.compile(src, listOf("-classpath", System.getProperty("java.class.path") ?: "."))
            expect("com.example.jc.Hello" in outExplicit).toBe(true)
            val outCached = compiler.compile(src, listOf("-Xlint:none"))
            expect("com.example.jc.Hello" in outCached).toBe(true)
            expect(compiler.cacheHitCount).toBe(1L)
        } finally {
            Thread.currentThread().contextClassLoader = prevCl
        }

        URLClassLoader(arrayOf(File(".").toURI().toURL()), null).use { }
    }

    it("testRuntimeSupportHelpersOverloadedNewInstanceAndDirectDexFallbacks") {
        val hooks = Near100DefaultSubHooks()
        expect(JvmDynamoRuntimeSupport.currentReceiver()).toBeNull()
        expect(JvmDynamoRuntimeSupport.isF32Truthy(0.0f)).toBe(false)
        expect(JvmDynamoRuntimeSupport.isF32Truthy(Float.NaN)).toBe(false)
        expect(JvmDynamoRuntimeSupport.isF32Truthy(1.25f)).toBe(true)
        expect(JvmDynamoRuntimeSupport.isF64Truthy(0.0)).toBe(false)
        expect(JvmDynamoRuntimeSupport.isF64Truthy(Double.NaN)).toBe(false)
        expect(JvmDynamoRuntimeSupport.isF64Truthy(-3.5)).toBe(true)

        expect(JvmDynamoRuntimeSupport.toBoolean(1)).toBe(true)
        expect(JvmDynamoRuntimeSupport.toInt("12")).toBe(12)
        expect(JvmDynamoRuntimeSupport.toLong("34")).toBe(34L)
        expect(JvmDynamoRuntimeSupport.toDouble("5.5")).toBe(5.5)
        expect {
            JvmDynamoRuntimeSupport.unboxStr(null)
        }.toThrow(DynamoException::class)

        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)
        val probeFn = DynamoIrBuilder("probe", "probe", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()
        val compiled = engine.compileModule(
            DynamoModule("ProbeMod", "com.example.probe", functions = listOf(probeFn)),
            hooks
        )
        val holderCls = compiled.loadedClasses.getValue("com.example.probe.ProbeMod")

        expect(JvmDynamoRuntimeSupport.callDirect(holderCls, hooks, "extCall", arrayOf(99L))).toBe("ext:99")

        val iaeStr = JvmDynamoRuntimeSupport.newInstance(
            holderCls,
            hooks,
            "java.lang.IllegalArgumentException",
            arrayOf("msg-1")
        ) as IllegalArgumentException
        expect(iaeStr.message).toBe("msg-1")

        val sbInt = JvmDynamoRuntimeSupport.newInstance(
            holderCls,
            hooks,
            "java.lang.StringBuilder",
            arrayOf(16)
        ) as StringBuilder
        expect(sbInt.capacity()).toBe(16)

        val reStr = JvmDynamoRuntimeSupport.newInstance(
            holderCls,
            hooks,
            "java.lang.RuntimeException",
            arrayOf("re-msg")
        ) as RuntimeException
        expect(reStr.message).toBe("re-msg")

        expect(
            JvmDynamoRuntimeSupport.newInstance(
                holderCls,
                hooks,
                "java.lang.StringBuilder",
                arrayOf("abc")
            )
        ).toBe("fallback:java.lang.StringBuilder:1")

        expect(
            JvmDynamoRuntimeSupport.newInstance(holderCls, hooks, "java.lang.Number", emptyArray())
        ).toBe("fallback:java.lang.Number:0")
        expect(
            JvmDynamoRuntimeSupport.newInstance(holderCls, hooks, "java.lang.Runnable", emptyArray())
        ).toBe("fallback:java.lang.Runnable:0")
        expect(
            JvmDynamoRuntimeSupport.newInstance(holderCls, hooks, "com.example.nope.MissingType", arrayOf(1))
        ).toBe("fallback:com.example.nope.MissingType:1")

        expect(
            JvmDynamoRuntimeSupport.newInstance(
                holderCls,
                hooks,
                "java.lang.IllegalArgumentException",
                arrayOf(RuntimeException("cause"))
            ) is IllegalArgumentException
        ).toBe(true)

        expect(JvmDynamoRuntimeSupport.dexDynBinary(holderCls, DynamoOpcode.DYN_ADD.ordinal, 4L, 5L)).toBe(9L)
        expect(JvmDynamoRuntimeSupport.dexDynCompare(holderCls, DynamoOpcode.DYN_LT.ordinal, 1L, 2L)).toBe(true)
        expect(JvmDynamoRuntimeSupport.dexDynUnary(holderCls, DynamoOpcode.DYN_NEG.ordinal, 5L)).toBe(-5L)

        val plainMap = mutableMapOf<String, Any?>("k" to 77L)
        expect(JvmDynamoRuntimeSupport.dexGetPropIc(holderCls, plainMap, "k", "probe", 0)).toBe(77L)
        JvmDynamoRuntimeSupport.dexSetPropIc(holderCls, plainMap, 88L, "k", "probe", 0)
        expect(plainMap["k"]).toBe(88L)

        val missingSlotShape = Near100Shape(999, emptyMap(), emptyArray())
        expect(JvmDynamoRuntimeSupport.dexGetPropIc(holderCls, missingSlotShape, "absent", "probe", 0)).toBeNull()
        JvmDynamoRuntimeSupport.dexSetPropIc(holderCls, missingSlotShape, "v", "absent", "probe", 0)
        expect(hooks.dynProps["absent"]).toBe("v")
        expect(JvmDynamoRuntimeSupport.dexCallMethodIc(holderCls, missingSlotShape, arrayOf(42L), "dynM", "probe", 0)).toBe("dynM:42")

        compiled.close()
    }

    it("testBootstrapDynOpsFastPathsOverridesAndMegamorphicPics") {
        val opsFn = DynamoIrBuilder(
            id = "allDynOps",
            name = "allDynOps",
            params = listOf(
                DynamoParamDecl("li", DynamoType.I64),
                DynamoParamDecl("ri", DynamoType.I64),
                DynamoParamDecl("ld", DynamoType.F64),
                DynamoParamDecl("rd", DynamoType.F64)
            ),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            switchToBlock(entry)
            val li = allocReg(DynamoType.I64)
            val ri = allocReg(DynamoType.I64)
            val ld = allocReg(DynamoType.F64)
            val rd = allocReg(DynamoType.F64)
            val tmp = allocReg(DynamoType.Dynamic)
            loadParam(li, 0)
            loadParam(ri, 1)
            loadParam(ld, 2)
            loadParam(rd, 3)

            for (op in listOf(
                DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
                DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
                DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR, DynamoOpcode.DYN_BIT_XOR,
                DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR,
                DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ,
                DynamoOpcode.DYN_STRICT_NE, DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE,
                DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP
            )) {
                dynBinary(op, tmp, li, ri)
            }
            for (op in listOf(
                DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
                DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
                DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ,
                DynamoOpcode.DYN_STRICT_NE, DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE,
                DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP
            )) {
                dynBinary(op, tmp, ld, rd)
            }
            val retVal = allocReg(DynamoType.I64)
            dynBinary(DynamoOpcode.DYN_ADD, tmp, li, ri)
            unbox(retVal, tmp, DynamoType.I64)
            ret(retVal)
        }.build()

        val icFn = DynamoIrBuilder(
            id = "icStress",
            name = "icStress",
            params = listOf(DynamoParamDecl("obj", DynamoType.Dynamic), DynamoParamDecl("v", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            val obj = allocReg(DynamoType.Dynamic)
            val v = allocReg(DynamoType.Dynamic)
            val got = allocReg(DynamoType.Dynamic)
            val mres = allocReg(DynamoType.Dynamic)
            val sum = allocReg(DynamoType.Dynamic)
            loadParam(obj, 0)
            loadParam(v, 1)
            getPropIc(got, obj, "x")
            setPropIc(obj, "x", v)
            callMethodIc(mres, obj, "dynM", intArrayOf(v))
            strConcatN(sum, intArrayOf(got, mres))
            ret(sum)
        }.build()

        val subHooks = Near100DefaultSubHooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)
        val mod = DynamoModule("DynStressMod", "com.example.dynstress", functions = listOf(opsFn, icFn))
        val compiled1 = engine.compileModule(mod, subHooks)
        expect(compiled1.invokeFunction("allDynOps", arrayOf(5L, 2L, 6.0, 2.0))).toBe(7L)

        val callable = object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any? = "call:${args[0]}"
        }
        val shapes = (1..6).map { id ->
            Near100Shape(id, mapOf("x" to 0, "dynM" to 1), arrayOf("p$id-", callable))
        }
        expect(compiled1.invokeFunction("icStress", arrayOf(shapes[0], 1L))).toBe("p1-call:1")
        expect(compiled1.invokeFunction("icStress", arrayOf(shapes[0], 2L))).toBe("1call:2")
        for (i in 1..5) {
            compiled1.invokeFunction("icStress", arrayOf(shapes[i], i.toLong()))
        }
        val nullMemberShape = Near100Shape(99, mapOf("x" to 0, "dynM" to 1), arrayOf("nm-", null))
        expect(compiled1.invokeFunction("icStress", arrayOf(nullMemberShape, 8L))).toBe("nm-dynM:8")
        val mapTarget = mutableMapOf<String, Any?>("x" to "m-")
        expect(compiled1.invokeFunction("icStress", arrayOf(mapTarget, 9L))).toBe("m-dynM:9")
        compiled1.close()

        val overrideHooks = Near100OverrideHooks()
        val compiled2 = engine.compileModule(mod, overrideHooks)
        expect(compiled2.invokeFunction("allDynOps", arrayOf(5L, 2L, 6.0, 2.0))).toBe(1007L)
        compiled2.close()

        val dexOnlyFn = DynamoIrBuilder(
            id = "dexExtra",
            name = "dexExtra",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Str
        ).apply {
            val a = allocReg(DynamoType.Dynamic)
            val b = allocReg(DynamoType.Dynamic)
            val c = allocReg(DynamoType.Dynamic)
            val neg = allocReg(DynamoType.Dynamic)
            val pos = allocReg(DynamoType.Dynamic)
            val bnot = allocReg(DynamoType.Dynamic)
            val lnot = allocReg(DynamoType.Dynamic)
            val cmp = allocReg(DynamoType.Dynamic)
            val tb = allocReg(DynamoType.Bool)
            val tof = allocReg(DynamoType.Str)
            val inst = allocReg(DynamoType.Bool)
            val out = allocReg(DynamoType.Str)
            loadParam(a, 0)
            loadParam(b, 1)
            dynBinary(DynamoOpcode.DYN_CONCAT, c, a, b)
            dynUnary(DynamoOpcode.DYN_NEG, neg, a)
            dynUnary(DynamoOpcode.DYN_POS, pos, a)
            dynUnary(DynamoOpcode.DYN_BIT_NOT, bnot, a)
            dynUnary(DynamoOpcode.DYN_NOT, lnot, a)
            dynBinary(DynamoOpcode.DYN_SPACESHIP, cmp, a, b)
            dynUnary(DynamoOpcode.DYN_TO_BOOL, tb, a)
            dynUnary(DynamoOpcode.DYN_TYPEOF, tof, a)
            dynInstanceOf(inst, c, targetReg = b)
            strConcatN(out, intArrayOf(c, tof))
            ret(out)
        }.build()
        val dexEngine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0, dexCompatible = true)
        val dexCompiled = dexEngine.compileModule(
            DynamoModule("DexCovMod", "com.example.dexcov", functions = listOf(icFn, dexOnlyFn)),
            Near100DefaultSubHooks()
        )
        expect(dexCompiled.invokeFunction("dexExtra", arrayOf(5L, 3L))).toBe("53number")
        val dexShapes = (1..7).map { id ->
            Near100Shape(id, mapOf("x" to 0, "dynM" to 1), arrayOf("d$id-", callable))
        }
        dexCompiled.invokeFunction("icStress", arrayOf(dexShapes[0], 1L))
        dexCompiled.invokeFunction("icStress", arrayOf(dexShapes[0], 2L))
        for (i in 1..6) {
            dexCompiled.invokeFunction("icStress", arrayOf(dexShapes[i], i.toLong()))
        }
        val mapDex = mutableMapOf<String, Any?>("x" to "md-")
        expect(dexCompiled.invokeFunction("icStress", arrayOf(mapDex, 4L))).toBe("md-dynM:4")
        dexCompiled.close()
    }

    it("testFinallyComplexPathsTableswitchSelfLoopCatchThrowAndGeneratorCaptures") {
        val hooks = Near100DefaultSubHooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)

        val multiExitFinally = DynamoIrBuilder(
            id = "multiExitFin",
            name = "multiExitFin",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.Str
        ).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val finB = createBlock("finB")
            val finLoop = createBlock("finLoop")
            val finDone = createBlock("finDone")
            val exitA = createBlock("exitA")
            val exitB = createBlock("exitB")

            val mode = allocReg(DynamoType.I64)
            val zero = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val cmp = allocReg(DynamoType.Bool)
            val cnt = allocReg(DynamoType.I64)
            val loopDone = allocReg(DynamoType.Bool)
            val out = allocReg(DynamoType.Str)

            switchToBlock(entry)
            loadParam(mode, 0)
            constI64(zero, 0L)
            constI64(one, 1L)
            constI64(cnt, 2L)
            jump(tryB)

            switchToBlock(tryB)
            cmpI64(cmp, mode, zero, DynamoCmpPredicate.EQ)
            branchIfTrue(cmp, exitA, exitB)

            switchToBlock(finB)
            jump(finLoop)

            switchToBlock(finLoop)
            subI64(cnt, cnt, one)
            cmpI64(loopDone, cnt, zero, DynamoCmpPredicate.GT)
            branchIfTrue(loopDone, finLoop, finDone)

            switchToBlock(finDone)
            retVoid()

            switchToBlock(exitA)
            constStr(out, "exit-A")
            ret(out)

            switchToBlock(exitB)
            constStr(out, "exit-B")
            ret(out)

            addTryRegion(tryB, tryB, finB, finallyBlock = finB)
        }.build()

        val nestedReturnFin = DynamoIrBuilder("nestedRetFin", "nestedRetFin", returnType = DynamoType.Str).apply {
            val entry = createBlock("entry")
            val outerTry = createBlock("outerTry")
            val innerTry = createBlock("innerTry")
            val innerFin = createBlock("innerFin")
            val outerFin = createBlock("outerFin")
            val out = allocReg(DynamoType.Str)
            val unused = allocReg(DynamoType.Dynamic)
            val msg = allocReg(DynamoType.Str)

            switchToBlock(entry)
            jump(outerTry)

            switchToBlock(outerTry)
            jump(innerTry)

            switchToBlock(innerTry)
            constStr(out, "nested-ret")
            ret(out)

            switchToBlock(innerFin)
            constStr(msg, "inner")
            callDirect(unused, "extCall", intArrayOf(msg))
            retVoid()

            switchToBlock(outerFin)
            constStr(msg, "outer")
            callDirect(unused, "extCall", intArrayOf(msg))
            retVoid()

            addTryRegion(innerTry, innerTry, innerFin, finallyBlock = innerFin)
            addTryRegion(outerTry, innerFin, outerFin, finallyBlock = outerFin)
        }.build()

        val catchThrowsFin = DynamoIrBuilder("catchThrowsFin", "catchThrowsFin", returnType = DynamoType.Str).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val catchB = createBlock("catchB")
            val finB = createBlock("finB")
            val ex = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val ex2 = allocReg(DynamoType.Ref("java.lang.IllegalStateException"))
            val caught = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val msg = allocReg(DynamoType.Str)
            val unused = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            jump(tryB)

            switchToBlock(tryB)
            newInstance(ex, "java.lang.IllegalArgumentException")
            throwEx(ex)

            switchToBlock(catchB)
            catchException(caught)
            newInstance(ex2, "java.lang.IllegalStateException")
            throwEx(ex2)

            switchToBlock(finB)
            constStr(msg, "catch-threw-fin")
            callDirect(unused, "extCall", intArrayOf(msg))
            retVoid()

            addTryRegion(tryB, tryB, catchB, finallyBlock = finB, catchReg = caught, catchTypeFqn = "java.lang.IllegalArgumentException")
        }.build()

        val dynVoidFin = DynamoIrBuilder("dynVoidFin", "dynVoidFin", returnType = DynamoType.Dynamic).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val finB = createBlock("finB")
            switchToBlock(entry)
            jump(tryB)
            switchToBlock(tryB)
            retVoid()
            switchToBlock(finB)
            retVoid()
            addTryRegion(tryB, tryB, finB, finallyBlock = finB)
        }.build()

        val genFn = DynamoIrBuilder(
            id = "genCap",
            name = "genCap",
            params = listOf(DynamoParamDecl("p0", DynamoType.I64)),
            returnType = DynamoType.Dynamic,
            isGenerator = true
        ).apply {
            val entry = createBlock("entry")
            val tryB = createBlock("tryB")
            val rP0 = allocReg(DynamoType.I64)
            val rCap = allocReg(DynamoType.I64)
            val rOob = allocReg(DynamoType.I64)
            val rEnv = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rUnused = allocReg(DynamoType.Dynamic)

            switchToBlock(entry)
            loadParam(rP0, 0)
            loadParam(rCap, 1)
            loadParam(rOob, 5)
            loadEnv(rEnv, "cap0")
            addI64(rSum, rP0, rCap)
            addI64(rSum, rSum, rEnv)
            yieldValue(rUnused, rSum)
            yieldValue(-1, -1)
            jump(tryB)

            switchToBlock(tryB)
            ret(rSum)
        }.build().copy(captureNames = listOf("cap0"), captureIsByRef = booleanArrayOf(false))

        val compiled = engine.compileModule(
            DynamoModule(
                "FinGenMod",
                "com.example.fingen",
                functions = listOf(multiExitFinally, nestedReturnFin, catchThrowsFin, dynVoidFin, genFn)
            ),
            hooks
        )

        expect(compiled.invokeFunction("multiExitFin", arrayOf(0L))).toBe("exit-A")
        expect(compiled.invokeFunction("multiExitFin", arrayOf(1L))).toBe("exit-B")

        hooks.externalCalls.clear()
        expect(compiled.invokeFunction("nestedRetFin")).toBe("nested-ret")
        expect(hooks.externalCalls).toEqual(listOf("inner", "outer"))

        hooks.externalCalls.clear()
        expect { compiled.invokeFunction("catchThrowsFin") }.toThrow(IllegalStateException::class)
        expect(hooks.externalCalls).toEqual(listOf("catch-threw-fin"))

        expect(compiled.invokeFunction("dynVoidFin")).toBe(Unit)

        val gen = (compiled.getFunction("genCap") as JvmCompiledFunction)
            .invokeWithCaptures(arrayOf(10L), null, arrayOf(32L)) as JvmGenerator
        expect(gen.next()).toBe(74L)
        expect(gen.next()).toBeNull()
        expect(gen.step()).toEqual(JvmGenerator.StepResult(74L, done = true))
        expect(gen.isDone).toBe(true)
        expect(gen.finalValue).toBe(74L)
        compiled.close()
    }

    it("testConversionsBranchesUnusedDstStaticEnumAwaitAndStackMapMerges") {
        val hooks = Near100DefaultSubHooks()
        val engine = JvmDynamoEngine(strictPolicy(), optimizationLevel = DynamoOptimizationLevel.O0)

        val apiIface = DynamoInterfaceDecl(
            name = "WorkerApi",
            packageName = "com.example.oopcov",
            constants = mapOf("IFACE_K" to 55L),
            methods = listOf(
                DynamoMethodDecl(
                    name = "compute",
                    function = DynamoFunctionDecl(
                        id = "WorkerApi_compute",
                        name = "compute",
                        params = listOf(DynamoParamDecl("v", DynamoType.I64)),
                        returnType = DynamoType.I64,
                        blocks = emptyList(),
                        registerCount = 0,
                        registerTypes = emptyList()
                    ),
                    modifiers = setOf(DynamoModifier.ABSTRACT)
                )
            )
        )

        val baseCls = DynamoClassDecl(
            name = "BaseEntity",
            packageName = "com.example.oopcov",
            staticFields = listOf(DynamoFieldDecl("COUNTER", DynamoType.I64, initialValue = 10L)),
            constants = mapOf("BASE_TAG" to "base"),
            methods = listOf(
                DynamoMethodDecl(
                    name = "pingVoid",
                    function = DynamoIrBuilder(
                        id = "BaseEntity_pingVoid",
                        name = "pingVoid",
                        returnType = DynamoType.Void
                    ).apply {
                        retVoid()
                    }.build()
                )
            )
        )

        val subACls = DynamoClassDecl(
            name = "SubA",
            packageName = "com.example.oopcov",
            superClass = "com.example.oopcov.BaseEntity",
            interfaces = listOf("com.example.oopcov.WorkerApi"),
            methods = listOf(
                DynamoMethodDecl(
                    name = "compute",
                    function = DynamoIrBuilder(
                        id = "SubA_compute",
                        name = "compute",
                        params = listOf(DynamoParamDecl("v", DynamoType.I64)),
                        returnType = DynamoType.I64
                    ).apply {
                        val rV = allocReg(DynamoType.I64)
                        loadParam(rV, 0)
                        ret(rV)
                    }.build()
                )
            )
        )
        val subBCls = DynamoClassDecl(
            name = "SubB",
            packageName = "com.example.oopcov",
            superClass = "com.example.oopcov.BaseEntity"
        )

        val statusEnum = DynamoEnumDecl(
            name = "Status",
            packageName = "com.example.oopcov",
            backingType = DynamoType.I32,
            entries = listOf(
                DynamoEnumEntryDecl("OK", backingValue = 200),
                DynamoEnumEntryDecl("FAIL", backingValue = 500)
            ),
            constants = mapOf("ENUM_TAG" to "status")
        )

        val retI64Helper = DynamoIrBuilder("retI64H", "retI64H", returnType = DynamoType.I64).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 9L)
            ret(r)
        }.build()
        val retStrHelper = DynamoIrBuilder("retStrH", "retStrH", returnType = DynamoType.Str).apply {
            val r = allocReg(DynamoType.Str)
            constStr(r, "hi")
            ret(r)
        }.build()

        val kitchenSinkFn = DynamoIrBuilder(
            id = "kitchenSink",
            name = "kitchenSink",
            params = listOf(
                DynamoParamDecl("mode", DynamoType.I32),
                DynamoParamDecl("f32", DynamoType.F32),
                DynamoParamDecl("f64", DynamoType.F64),
                DynamoParamDecl("dyn", DynamoType.Dynamic),
                DynamoParamDecl("api", DynamoType.Ref("com.example.oopcov.WorkerApi"))
            ),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val brA = createBlock("brA")
            val brB = createBlock("brB")
            val brNull = createBlock("brNull")
            val mergeEntity = createBlock("mergeEntity")
            val f32True = createBlock("f32True")
            val f64False = createBlock("f64False")
            val dynTrue = createBlock("dynTrue")
            val fin = createBlock("fin")

            val pMode = allocReg(DynamoType.I32)
            val pF32 = allocReg(DynamoType.F32)
            val pF64 = allocReg(DynamoType.F64)
            val pDyn = allocReg(DynamoType.Dynamic)
            val pApi = allocReg(DynamoType.Ref("com.example.oopcov.WorkerApi"))

            val rI8 = allocReg(DynamoType.I8)
            val rU8 = allocReg(DynamoType.U8)
            val rI16 = allocReg(DynamoType.I16)
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rF32 = allocReg(DynamoType.F32)
            val rF64 = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rBoxed = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.ArrayOf(DynamoType.I64))
            val rMap = allocReg(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
            val rMergedBase = allocReg(DynamoType.Ref("com.example.oopcov.BaseEntity"))
            val rSubA = allocReg(DynamoType.Ref("com.example.oopcov.SubA"))
            val rSubB = allocReg(DynamoType.Ref("com.example.oopcov.SubB"))
            val rMergedEx = allocReg(DynamoType.Ref("java.lang.Throwable"))
            val rIae = allocReg(DynamoType.Ref("java.lang.IllegalArgumentException"))
            val rIse = allocReg(DynamoType.Ref("java.lang.IllegalStateException"))
            val rEnum = allocReg(DynamoType.Ref("com.example.oopcov.Status"))
            val rEnumVal = allocReg(DynamoType.I32)
            val rStat = allocReg(DynamoType.I64)
            val rStrStat = allocReg(DynamoType.Str)
            val rNullDyn = allocReg(DynamoType.Dynamic)
            val rArrOrStr = allocReg(DynamoType.Dynamic)
            val rEnumMerge = allocReg(DynamoType.Dynamic)
            val rApiMerge = allocReg(DynamoType.Dynamic)
            val rAwait = allocReg(DynamoType.Dynamic)
            val rVoidUnit = allocReg(DynamoType.Dynamic)
            val rZero = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)

            switchToBlock(entry)
            loadParam(pMode, 0)
            loadParam(pF32, 1)
            loadParam(pF64, 2)
            loadParam(pDyn, 3)
            loadParam(pApi, 4)
            constI64(rZero, 0L)
            constNull(rNullDyn)

            move(rI64, pMode)
            move(rF32, pMode)
            move(rF64, pMode)
            move(rI32, rI64)
            move(rF32, rI64)
            move(rF64, rI64)
            move(rI32, pF32)
            move(rI64, pF32)
            move(rF64, pF32)
            move(rI32, pF64)
            move(rI64, pF64)
            move(rF32, pF64)
            move(rI8, rI32)
            move(rU8, rI32)
            move(rI16, rI32)
            move(rBool, pF32)
            move(rBool, pF64)

            addF64(rF64, pF64, pF64)
            subF64(rF64, rF64, pF64)
            mulF64(rF64, rF64, pF64)
            divF64(rF64, rF64, pF64)
            remF64(rF64, rF64, pF64)
            negF64(rF64, rF64)
            convI64ToF64(rF64, rI64)
            convF64ToI64(rI64, pF64)
            convI32ToI64(rI64, pMode)
            convI64ToI32(rI32, rI64)
            for (pred in DynamoCmpPredicate.entries) {
                cmpF64(rCmp, pF64, rF64, pred)
                cmpI64(rCmp, rI64, rZero, pred)
            }

            for (pt in listOf(
                DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16,
                DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64
            )) {
                box(rBoxed, pMode, pt)
                unbox(rI64, rBoxed, pt)
            }
            box(rStr, pDyn, DynamoType.Str)
            unbox(rStr, pDyn, DynamoType.Str)
            box(rArr, rNullDyn, DynamoType.ArrayOf(DynamoType.I64))
            unbox(rArr, rArr, DynamoType.ArrayOf(DynamoType.I64))
            box(rMap, rNullDyn, DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
            unbox(rMap, rMap, DynamoType.MapOf(DynamoType.Str, DynamoType.I64))

            callDirect(-1, "retI64H")
            callDirect(-1, "retStrH")

            awaitValue(rAwait, pDyn)

            getStatic(rStat, "com.example.oopcov.WorkerApi.IFACE_K")
            getStatic(rStrStat, "com.example.oopcov.BaseEntity.BASE_TAG")
            getStatic(rStat, "com.example.oopcov.BaseEntity.COUNTER")
            setStatic("com.example.oopcov.BaseEntity.COUNTER", rZero)
            getStatic(rEnum, "com.example.oopcov.Status.OK")
            getField(rEnumVal, rEnum, "value")
            getStatic(rStrStat, "com.example.oopcov.Status.ENUM_TAG")

            newInstance(rSubA, "com.example.oopcov.SubA")
            callVirtual(rI64, pApi, "compute", intArrayOf(rI64))
            callVirtual(rVoidUnit, rSubA, "pingVoid")
            callVirtual(-1, rSubA, "pingVoid")

            dynInstanceOf(rCmp, pDyn, typeName = "[Ljava/lang/String;")

            cmpI64(rCmp, rI64, rZero, DynamoCmpPredicate.GT)
            branchIfTrue(rCmp, brA, brB)

            switchToBlock(brA)
            newInstance(rSubA, "com.example.oopcov.SubA")
            move(rMergedBase, rSubA)
            newInstance(rIae, "java.lang.IllegalArgumentException")
            move(rMergedEx, rIae)
            move(rArrOrStr, rArr)
            move(rEnumMerge, rEnum)
            move(rApiMerge, pApi)
            jump(mergeEntity)

            switchToBlock(brB)
            newInstance(rSubB, "com.example.oopcov.SubB")
            move(rMergedBase, rSubB)
            newInstance(rIse, "java.lang.IllegalStateException")
            move(rMergedEx, rIse)
            move(rArrOrStr, rStrStat)
            move(rEnumMerge, rSubB)
            move(rApiMerge, rSubB)
            cmpI64(rCmp, rI64, rZero, DynamoCmpPredicate.EQ)
            branchIfTrue(rCmp, brNull, mergeEntity)

            switchToBlock(brNull)
            constNull(rMergedBase)
            jump(mergeEntity)

            switchToBlock(mergeEntity)
            dynInstanceOf(rCmp, rMergedBase, typeName = "com.example.oopcov.BaseEntity")
            dynInstanceOf(rCmp, rMergedEx, typeName = "java.lang.RuntimeException")
            branchIfTrue(pF32, f32True, f64False)

            switchToBlock(f32True)
            branchIfFalse(pF64, fin, f64False)

            switchToBlock(f64False)
            branchIfTrue(pDyn, dynTrue, fin)

            switchToBlock(dynTrue)
            jump(fin)

            switchToBlock(fin)
            ret(rEnumVal)
        }.build()

        val guardUnknownFn = DynamoIrBuilder("guardUnk", "guardUnk", params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)), returnType = DynamoType.I64).apply {
            val e = createBlock("e")
            val p = createBlock("p")
            val f = createBlock("f")
            val x = allocReg(DynamoType.Dynamic)
            val r = allocReg(DynamoType.I64)
            switchToBlock(e)
            loadParam(x, 0)
            guardType(x, DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)), p, f)
            switchToBlock(p)
            constI64(r, 1L)
            ret(r)
            switchToBlock(f)
            constI64(r, 0L)
            ret(r)
        }.build()

        val dynBranchFn = DynamoIrBuilder("dynBr", "dynBr", params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)), returnType = DynamoType.I64).apply {
            val e = createBlock("e")
            val t = createBlock("t")
            val f = createBlock("f")
            val x = allocReg(DynamoType.Dynamic)
            val r = allocReg(DynamoType.I64)
            switchToBlock(e)
            loadParam(x, 0)
            branchIfTrue(x, t, f)
            switchToBlock(t)
            constI64(r, 1L)
            ret(r)
            switchToBlock(f)
            constI64(r, 0L)
            ret(r)
        }.build()

        val compiled = engine.compileModule(
            DynamoModule(
                name = "OopCovMod",
                packageName = "com.example.oopcov",
                interfaces = listOf(apiIface),
                classes = listOf(baseCls, subACls, subBCls),
                enums = listOf(statusEnum),
                functions = listOf(retI64Helper, retStrHelper, kitchenSinkFn, guardUnknownFn, dynBranchFn)
            ),
            hooks
        )

        val subAInst = compiled.loadedClasses.getValue("com.example.oopcov.SubA").getConstructor().newInstance()
        expect(compiled.invokeFunction("kitchenSink", arrayOf(1, 2.5f, 3.5, "ok", subAInst))).toBe(200L)
        expect(compiled.invokeFunction("kitchenSink", arrayOf(0, 0.0f, 0.0, false, subAInst))).toBe(200L)
        expect(compiled.invokeFunction("guardUnk", arrayOf(mapOf("a" to 1)))).toBe(0L)
        expect(compiled.invokeFunction("dynBr", arrayOf(true))).toBe(1L)
        expect(compiled.invokeFunction("dynBr", arrayOf(false))).toBe(0L)
        compiled.close()
    }
}
