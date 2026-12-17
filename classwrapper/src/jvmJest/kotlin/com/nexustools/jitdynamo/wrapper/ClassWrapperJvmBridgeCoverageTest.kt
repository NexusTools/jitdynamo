package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.util.function.IntUnaryOperator

internal open class OpenWithExtraModifiers {
    @Suppress("unused")
    private fun hiddenPrivate(): Int = 1
    fun finalMethod(): Int = 2
    open fun overridableMethod(x: Int): Int = x
    companion object {
        @JvmStatic
        fun staticHelper(): Int = 3
    }
}

internal open class OpenNoZeroArg(val x: Int)

internal interface ArrayAndAdapterProxy {
    fun sumInts(parts: Array<String>): IntArray
    fun takeAnyReturnDouble(x: Any): Double
    fun takeAnyReturnInt(x: Any): Int
    fun takeAnyReturnLong(x: Any): Long
    fun takeAnyReturnFloat(x: Any): Float
    fun takeAnyReturnBool(x: Any): Boolean
    fun takeAnyReturnByte(x: Any): Byte
    fun takeAnyReturnShort(x: Any): Short
    fun takeAnyReturnChar(x: Any): Char
    fun takeAnyReturnStr(x: Any): String
    fun staticArityNoThis(x: Int): Int
    fun asyncMethod(x: Int): Int
    fun undeclaredMethod(x: Int): String
}

private enum class BackingBridgeEnum { FIRST, SECOND }

private enum class UnmatchedBridgeEnum { UNMATCHED }

internal class PrivateMultiCtor private constructor() {
    @Suppress("unused")
    private constructor(x: Int) : this()
}

internal class NoZeroArgCtor(val x: Int)

internal class MultiTypeCtor {
    var kind: String = ""

    @Suppress("unused")
    constructor(xs: List<*>) {
        kind = "list"
    }

    @Suppress("unused")
    constructor(m: Map<*, *>) {
        kind = "map"
    }
}

internal interface ClosedCallProxy {
    fun ping(x: Int): Int
}

internal interface JavacDispatchProxy {
    fun staticArityNoThis(x: Int): Int
    fun externHooked(x: Int): String
    fun aliasToStatic(x: Int): Int
    fun aliasLoadThis(x: Int): Int
}

private open class BasePojo(
    @Suppress("unused")
    var baseFlag: Boolean = false
)

private class SubPojo(
    @Suppress("unused")
    var bVal: Byte = 0,
    @Suppress("unused")
    var sVal: Short = 0,
    @Suppress("unused")
    var iVal: Int = 0,
    @Suppress("unused")
    var lVal: Long = 0L,
    @Suppress("unused")
    var fVal: Float = 0f,
    @Suppress("unused")
    var dVal: Double = 0.0,
    @Suppress("unused")
    var strVal: String? = null,
    @Suppress("unused")
    var anyVal: Any? = null
) : BasePojo()

private class PlainShapeBacking(override val dynamoShapeId: Int = 1) : DynamoShapeObject {
    val slots = arrayOfNulls<Any?>(2)
    override fun readDynamoSlot(slot: Int): Any? = slots.getOrNull(slot)
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        if (slot in slots.indices) slots[slot] = value
    }
    override fun resolveDynamoSlot(name: String): Int = when (name) {
        "alpha" -> 0
        "beta" -> 1
        else -> -1
    }
}

@JestSuite
val classWrapperJvmBridgeCoverageSuite = jestSuite("ClassWrapperJvmBridgeCoverageTest") {
    it("jvmFactoryCoversJavaPackageArraysAdaptersStaticArityControllerMismatchAndErrorGuards") {
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? =
                "fallback:$methodName:${args.firstOrNull()}"

            override fun newArray(elements: Array<Any?>): Any = intArrayOf(7)
        }

        val mod = DynamoModule(
            name = "AdapterMod",
            packageName = "com.example.adapt",
            classes = listOf(
                DynamoClassDecl(
                    name = "AdapterTarget",
                    packageName = "com.example.adapt",
                    methods = listOf(
                        DynamoMethodDecl(
                            "applyAsInt",
                            function = DynamoIrBuilder("AT_applyAsInt", "applyAsInt", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e")
                                val r = allocReg(DynamoType.I32)
                                val r1 = allocReg(DynamoType.I32)
                                val rOut = allocReg(DynamoType.I32)
                                loadParam(r, 0)
                                constI32(r1, 5)
                                addI64(rOut, r, r1)
                                ret(rOut)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnDouble",
                            function = DynamoIrBuilder("AT_dbl", "takeAnyReturnDouble", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I64).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnInt",
                            function = DynamoIrBuilder("AT_int", "takeAnyReturnInt", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnLong",
                            function = DynamoIrBuilder("AT_long", "takeAnyReturnLong", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I64); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnFloat",
                            function = DynamoIrBuilder("AT_flt", "takeAnyReturnFloat", listOf(DynamoParamDecl("x", DynamoType.F32)), DynamoType.F32).apply {
                                createBlock("e"); val r = allocReg(DynamoType.F32); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnBool",
                            function = DynamoIrBuilder("AT_bool", "takeAnyReturnBool", listOf(DynamoParamDecl("x", DynamoType.Bool)), DynamoType.Bool).apply {
                                createBlock("e"); val r = allocReg(DynamoType.Bool); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnByte",
                            function = DynamoIrBuilder("AT_byte", "takeAnyReturnByte", listOf(DynamoParamDecl("x", DynamoType.I8)), DynamoType.I8).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I8); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnShort",
                            function = DynamoIrBuilder("AT_short", "takeAnyReturnShort", listOf(DynamoParamDecl("x", DynamoType.I16)), DynamoType.I16).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I16); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnChar",
                            function = DynamoIrBuilder("AT_char", "takeAnyReturnChar", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.Dynamic).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "takeAnyReturnStr",
                            function = DynamoIrBuilder("AT_str", "takeAnyReturnStr", listOf(DynamoParamDecl("x", DynamoType.Str)), DynamoType.Str).apply {
                                createBlock("e"); val r = allocReg(DynamoType.Str); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "staticArityNoThis",
                            modifiers = setOf(DynamoModifier.STATIC),
                            function = DynamoIrBuilder("AT_stat", "staticArityNoThis", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e")
                                val r = allocReg(DynamoType.I32)
                                val r2 = allocReg(DynamoType.I32)
                                val rOut = allocReg(DynamoType.I32)
                                loadParam(r, 0)
                                constI32(r2, 10)
                                addI64(rOut, r, r2)
                                ret(rOut)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "asyncMethod",
                            function = DynamoIrBuilder("AT_async", "asyncMethod", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32, isAsync = true).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "sumInts",
                            function = DynamoIrBuilder("AT_sumInts", "sumInts", listOf(DynamoParamDecl("parts", DynamoType.ArrayOf(DynamoType.Str))), DynamoType.ArrayOf(DynamoType.I32)).apply {
                                createBlock("e"); val r = allocReg(DynamoType.ArrayOf(DynamoType.I32)); newArray(r, intArrayOf()); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "overridableMethod",
                            function = DynamoIrBuilder("AT_ovr", "overridableMethod", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); loadParam(r, 0); ret(r)
                            }.build()
                        )
                    )
                )
            )
        )

        val factory = JvmClassWrapperFactory()
        // Before generation -> null
        expect(factory.getGeneratedClassBytes(IntUnaryOperator::class.java)).toBeNull()
        // Missing no-arg ctor -> IllegalArgumentException
        expect { factory.getOrGenerateWrapperClass(OpenNoZeroArg::class.java) }.toThrow(IllegalArgumentException::class)

        // Default tier omitted -> hits DynamoBackendBridge.defaultTier()
        val ctrl1 = DynamoClassController(mod, hooks)
        val ctrl2 = DynamoClassController(mod, hooks)
        val clsDecl = mod.classes.single()

        // java.* package interface -> generated into com/nexustools/jitdynamo/wrapper/generated/
        val unary1 = factory.wrapInterfaceOrClass(IntUnaryOperator::class.java, ctrl1, clsDecl)
        val unary2 = factory.wrapInterfaceOrClass(IntUnaryOperator::class.java, ctrl2, clsDecl)
        expect(unary1.applyAsInt(10)).toBe(15)
        // Same generated proxy class, different controller -> hits CONTROLLER_MATCHES_MH == false branch!
        expect(unary2.applyAsInt(20)).toBe(25)

        // Open class with final/private/static methods filtered by collectOverridableMethods
        val openProxy = factory.wrapInterfaceOrClass(OpenWithExtraModifiers::class.java, ctrl1, clsDecl)
        expect(openProxy.overridableMethod(33)).toBe(33)

        // Adapter proxy covering Any -> primitive/String coercion, primitive->primitive return, staticArityNoThis, undeclaredMethod
        val adaptProxy = factory.wrapInterfaceOrClass(ArrayAndAdapterProxy::class.java, ctrl1, clsDecl)
        expect(adaptProxy.takeAnyReturnDouble(7)).toBe(7.0)
        expect(adaptProxy.takeAnyReturnInt(8)).toBe(8)
        expect(adaptProxy.takeAnyReturnLong(9L)).toBe(9L)
        expect(adaptProxy.takeAnyReturnFloat(2.5)).toBe(2.5f)
        expect(adaptProxy.takeAnyReturnBool(true)).toBe(true)
        expect(adaptProxy.takeAnyReturnByte(6)).toBe(6.toByte())
        expect(adaptProxy.takeAnyReturnShort(11)).toBe(11.toShort())
        expect(adaptProxy.takeAnyReturnChar(65)).toBe('A')
        expect(adaptProxy.takeAnyReturnStr("ok")).toBe("ok")
        expect(adaptProxy.sumInts(arrayOf("a")).toList()).toEqual(listOf(7))
        expect(adaptProxy.staticArityNoThis(5)).toBe(15)
        expect(adaptProxy.undeclaredMethod(99)).toBe("fallback:undeclaredMethod:99")

        // Switch ctrl1 to JVM_JAVAC -> exercises asyncMethod on JVM_JAVAC (line 541) + stale compiledModuleRef in resolveCompiledReceiver
        ctrl1.switchTier(DynamoExecutionTier.JVM_JAVAC)
        expect(adaptProxy.asyncMethod(42)).toBe(42)
        expect(adaptProxy.takeAnyReturnInt(12)).toBe(12)

        ctrl1.close()
        ctrl2.close()
        factory.close()
        factory.close() // idempotent close
    }

    it("backendBridgeCoversMultiConstructorScoringFieldSyncEnumReceiverAndRollback") {
        val hooks = DynamoDefaultRuntimeHooks()

        val multiCtorMod = DynamoModule(
            name = "BridgeCovMod",
            packageName = "com.example.bridgecov",
            classes = listOf(
                DynamoClassDecl(
                    name = "MultiPerson",
                    packageName = "com.example.bridgecov",
                    fields = listOf(
                        DynamoFieldDecl("label", DynamoType.Str, initialValue = "init", hasExplicitInitializer = true),
                        DynamoFieldDecl("flag", DynamoType.Bool, initialValue = false, hasExplicitInitializer = true),
                        DynamoFieldDecl("count", DynamoType.I32, initialValue = 1, hasExplicitInitializer = true)
                    ),
                    constructors = listOf(
                        DynamoConstructorDecl(
                            function = DynamoIrBuilder("MP_str", "<init>", listOf(DynamoParamDecl("v", DynamoType.Str)), DynamoType.Void).apply {
                                createBlock("e")
                                val rT = allocReg(DynamoType.Ref("com.example.bridgecov.MultiPerson"))
                                val rV = allocReg(DynamoType.Str)
                                loadThis(rT); loadParam(rV, 0); setField(rT, "label", rV); retVoid()
                            }.build()
                        ),
                        DynamoConstructorDecl(
                            function = DynamoIrBuilder("MP_bool", "<init>", listOf(DynamoParamDecl("b", DynamoType.Bool)), DynamoType.Void).apply {
                                createBlock("e")
                                val rT = allocReg(DynamoType.Ref("com.example.bridgecov.MultiPerson"))
                                val rB = allocReg(DynamoType.Bool)
                                loadThis(rT); loadParam(rB, 0); setField(rT, "flag", rB); retVoid()
                            }.build()
                        ),
                        DynamoConstructorDecl(
                            function = DynamoIrBuilder("MP_int", "<init>", listOf(DynamoParamDecl("n", DynamoType.I32)), DynamoType.Void).apply {
                                createBlock("e")
                                val rT = allocReg(DynamoType.Ref("com.example.bridgecov.MultiPerson"))
                                val rN = allocReg(DynamoType.I32)
                                loadThis(rT); loadParam(rN, 0); setField(rT, "count", rN); retVoid()
                            }.build()
                        )
                    ),
                    methods = listOf(
                        DynamoMethodDecl(
                            "readCount",
                            function = DynamoIrBuilder("MP_readCount", "readCount", returnType = DynamoType.I32).apply {
                                createBlock("e")
                                val rT = allocReg(DynamoType.Ref("com.example.bridgecov.MultiPerson"))
                                val rC = allocReg(DynamoType.I32)
                                loadThis(rT); getField(rC, rT, "count"); ret(rC)
                            }.build()
                        )
                    )
                )
            ),
            enums = listOf(
                DynamoEnumDecl(
                    name = "BridgeEnum",
                    packageName = "com.example.bridgecov",
                    entries = listOf(DynamoEnumEntryDecl("FIRST"), DynamoEnumEntryDecl("SECOND")),
                    methods = listOf(
                        DynamoMethodDecl(
                            "tag",
                            function = DynamoIrBuilder("BE_tag", "tag", returnType = DynamoType.Str).apply {
                                createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "enum-ok"); ret(r)
                            }.build()
                        )
                    )
                )
            )
        )

        val ctrl = DynamoClassController(multiCtorMod, hooks, DynamoExecutionTier.JVM_BYTECODE)
        val h1 = ctrl.createInstanceHandle("MultiPerson")
        ctrl.invokeConstructor(h1, "MultiPerson", arrayOf("alice"))
        expect(h1.readProperty("label")).toBe("alice")
        val h2 = ctrl.createInstanceHandle("MultiPerson")
        ctrl.invokeConstructor(h2, "MultiPerson", arrayOf(true))
        expect(h2.readProperty("flag")).toBe(true)
        val h3 = ctrl.createInstanceHandle("MultiPerson")
        ctrl.invokeConstructor(h3, "MultiPerson", arrayOf(77))
        expect(ctrl.invokeMethod(h3, "readCount")).toBe(77)

        // Hot reload triggers resolveReceiverForInvoke when compiledModuleRef != compiledModule -> syncJvmObjectToSlots + syncSlotsToJvmObject
        ctrl.hotReload(multiCtorMod)
        expect(ctrl.invokeMethod(h3, "readCount")).toBe(77)

        // Enum receiver with backingObject Enum -> resolves matching enum constant in JvmCompiledModule, then switchTier(INTERPRETER)
        val enumHandle = ctrl.createInstanceHandle("BridgeEnum", backingObject = BackingBridgeEnum.SECOND)
        expect(ctrl.invokeMethod(enumHandle, "tag")).toBe("enum-ok")
        ctrl.switchTier(DynamoExecutionTier.INTERPRETER)
        expect(ctrl.invokeMethod(enumHandle, "tag")).toBe("enum-ok")
        // Verify constructor invocation on INTERPRETER tier
        val interpH = ctrl.createInstanceHandle("MultiPerson")
        ctrl.invokeConstructor(interpH, "MultiPerson", arrayOf(99))
        expect(interpH.readProperty("count")).toBe(99)
        ctrl.close()

        // readCompiledProperty / writeCompiledProperty on DynamoShapeObject & POJO with superclass and all coerceArg types
        val shape = PlainShapeBacking()
        expect(DynamoBackendBridge.writeCompiledProperty(shape, "alpha", "hello")).toBe(true)
        expect(DynamoBackendBridge.readCompiledProperty(shape, "alpha")).toEqual(true to "hello")
        expect(DynamoBackendBridge.writeCompiledProperty(shape, "missing", 1)).toBe(false)
        expect(DynamoBackendBridge.readCompiledProperty(shape, "missing")).toEqual(false to null)

        val pojo = SubPojo()
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "baseFlag", true)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "bVal", 4)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "sVal", 5)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "iVal", 6)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "lVal", 7)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "fVal", 1.5)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "dVal", 2.5)).toBe(true)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "strVal", null)).toBe(true)
        expect(DynamoBackendBridge.readCompiledProperty(pojo, "strVal")).toEqual(true to null)
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "strVal", 123)).toBe(true)
        expect(DynamoBackendBridge.readCompiledProperty(pojo, "strVal")).toEqual(true to "123")
        expect(DynamoBackendBridge.writeCompiledProperty(pojo, "anyVal", "raw")).toBe(true)
        expect(DynamoBackendBridge.readCompiledProperty(pojo, "baseFlag")).toEqual(true to true)

        // Controller constructor & switchTier failure cleanup when compileModule throws on JVM_BYTECODE
        val invalidIrMod = DynamoModule(
            name = "InvalidIrMod",
            functions = listOf(
                DynamoFunctionDecl(
                    id = "bad_guard",
                    name = "bad_guard",
                    blocks = listOf(
                        DynamoBasicBlock(
                            id = 0,
                            label = "entry",
                            instructions = listOf(
                                DynamoInstruction(DynamoOpcode.GUARD_TYPE, srcA = 0, targetBlock = 0, falseBlock = 0, typeArg = null)
                            )
                        )
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Dynamic)
                )
            )
        )
        expect {
            DynamoClassController(invalidIrMod, hooks, DynamoExecutionTier.JVM_BYTECODE)
        }.toThrow(com.nexustools.jitdynamo.ir.DynamoIrVerificationException::class)

        val switcher = DynamoClassController(invalidIrMod, hooks, DynamoExecutionTier.INTERPRETER)
        expect {
            switcher.switchTier(DynamoExecutionTier.JVM_BYTECODE)
        }.toThrow(com.nexustools.jitdynamo.ir.DynamoIrVerificationException::class)
        expect(switcher.currentTier).toBe(DynamoExecutionTier.INTERPRETER)
        switcher.close()
    }

    it("backendBridgeCoversCompileSessionDefaultsEnumMissesReflectionErrorsCtorScoringAndShapeSync") {
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? =
                "hook-method:$methodName"
        }

        val mod = DynamoModule(
            name = "ShortKeyMod",
            packageName = "",
            classes = listOf(
                DynamoClassDecl(
                    name = "ShortKeyBox",
                    packageName = "",
                    fields = listOf(
                        DynamoFieldDecl("alpha", DynamoType.Str, initialValue = "init", hasExplicitInitializer = true)
                    ),
                    methods = listOf(
                        DynamoMethodDecl(
                            "readAlpha",
                            function = DynamoIrBuilder("SKB_readAlpha", "readAlpha", returnType = DynamoType.Str).apply {
                                createBlock("e")
                                val rT = allocReg(DynamoType.Ref("ShortKeyBox"))
                                val rA = allocReg(DynamoType.Str)
                                loadThis(rT)
                                getField(rA, rT, "alpha")
                                ret(rA)
                            }.build()
                        )
                    )
                )
            ),
            enums = listOf(
                DynamoEnumDecl(
                    name = "BridgeEnum",
                    packageName = "",
                    entries = listOf(DynamoEnumEntryDecl("FIRST"), DynamoEnumEntryDecl("SECOND")),
                    methods = listOf(
                        DynamoMethodDecl(
                            "tag",
                            function = DynamoIrBuilder("BE2_tag", "tag", returnType = DynamoType.Str).apply {
                                createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "enum-ok"); ret(r)
                            }.build()
                        )
                    )
                )
            )
        )

        // Direct compileModule calls with default session = null for JVM_BYTECODE, JVM_JAVAC, and NATIVE_JIT
        val bcDirect = DynamoBackendBridge.compileModule(mod, hooks, DynamoExecutionTier.JVM_BYTECODE, DynamoTieringPolicy())
        bcDirect.close()
        val javacDirect = DynamoBackendBridge.compileModule(mod, hooks, DynamoExecutionTier.JVM_JAVAC, DynamoTieringPolicy())
        javacDirect.close()
        expect {
            DynamoBackendBridge.compileModule(mod, hooks, DynamoExecutionTier.NATIVE_JIT, DynamoTieringPolicy())
        }.toThrow(UnsupportedOperationException::class)

        // Inaccessible JDK private field (java.time is not --add-opens'd) -> ensureFieldAccessible throws DynamoException
        expect {
            DynamoBackendBridge.readCompiledProperty(java.time.LocalDate.of(2026, 1, 1), "year")
        }.toThrow(DynamoException::class)

        val ctrl = DynamoClassController(mod, hooks, DynamoExecutionTier.JVM_BYTECODE)
        val compiled = ctrl.compiledModule

        // loadedClasses[classDecl.name] fallback
        val altPkgDecl = DynamoClassDecl(name = "ShortKeyBox", packageName = "alt.pkg")
        val shortInst = DynamoBackendBridge.instantiateClass(compiled, altPkgDecl, emptyArray(), ctrl.createInstanceHandle("ShortKeyBox"))
        expect(shortInst).toBeNotNull()

        // classLoader.loadClass(qualifiedName) + selectConstructor public 0-arg fallback (3 args -> 0-arg StringBuilder)
        val sbDecl = DynamoClassDecl(name = "StringBuilder", packageName = "java.lang")
        val sbInst = DynamoBackendBridge.instantiateClass(compiled, sbDecl, arrayOf(1, 2, 3), ctrl.createInstanceHandle("StringBuilder"))
        expect(sbInst is StringBuilder).toBe(true)

        // Inaccessible JDK private constructor (java.time is not --add-opens'd) -> throws DynamoException
        val dateDecl = DynamoClassDecl(name = "LocalDate", packageName = "java.time")
        expect {
            DynamoBackendBridge.instantiateClass(compiled, dateDecl, arrayOf(2026, 1, 1), ctrl.createInstanceHandle("LocalDate"))
        }.toThrow(DynamoException::class)

        // selectConstructor private 0-arg fallback (2 args -> private 0-arg ctor)
        val privDecl = DynamoClassDecl(
            name = PrivateMultiCtor::class.java.simpleName,
            packageName = PrivateMultiCtor::class.java.packageName
        )
        val privInst = DynamoBackendBridge.instantiateClass(compiled, privDecl, arrayOf(1, 2), ctrl.createInstanceHandle("PrivateMultiCtor"))
        expect(privInst is PrivateMultiCtor).toBe(true)

        // selectConstructor ctors.first() fallback (no 0-arg ctor, 2 args -> 1-arg ctor)
        val noZeroDecl = DynamoClassDecl(
            name = NoZeroArgCtor::class.java.simpleName,
            packageName = NoZeroArgCtor::class.java.packageName
        )
        val noZeroInst = DynamoBackendBridge.instantiateClass(compiled, noZeroDecl, arrayOf(10, 20), ctrl.createInstanceHandle("NoZeroArgCtor"))
        expect((noZeroInst as NoZeroArgCtor).x).toBe(10)

        // scoreConstructorArgs `else -> 5` branch across List vs Map 1-arg constructors
        val multiTypeDecl = DynamoClassDecl(
            name = MultiTypeCtor::class.java.simpleName,
            packageName = MultiTypeCtor::class.java.packageName
        )
        val multiTypeInst = DynamoBackendBridge.instantiateClass(
            compiled,
            multiTypeDecl,
            arrayOf(listOf(1, 2)),
            ctrl.createInstanceHandle("MultiTypeCtor")
        )
        expect((multiTypeInst as MultiTypeCtor).kind).toBe("list")

        // Enum lookup miss (line 192), unmatched enum name fallback (line 198), and null backingObject (line 200)
        expect(ctrl.invokeMethod(ctrl.createInstanceHandle("NoSuchEnum"), "noSuchMethod")).toBe("hook-method:noSuchMethod")
        expect(ctrl.invokeMethod(ctrl.createInstanceHandle("BridgeEnum", backingObject = UnmatchedBridgeEnum.UNMATCHED), "tag")).toBe("enum-ok")
        expect(ctrl.invokeMethod(ctrl.createInstanceHandle("BridgeEnum", backingObject = null), "tag")).toBe("enum-ok")

        // syncJvmObjectToSlots DynamoShapeObject without __dynamoFieldNames (NoSuchMethodException line 368 + lines 318-321)
        val shape = PlainShapeBacking().apply { slots[0] = "synced-alpha" }
        val shapeHandle = ctrl.createInstanceHandle("ShortKeyBox")
        shapeHandle.writeProperty("alpha", "stale")
        shapeHandle.writeProperty("unknown", "keep")
        shapeHandle.compiledInstance = shape
        shapeHandle.compiledModuleRef = null
        expect(ctrl.invokeMethod(shapeHandle, "readAlpha")).toBe("synced-alpha")
        expect(shapeHandle.readProperty("alpha")).toBe("synced-alpha")
        expect(shapeHandle.readProperty("unknown")).toBe("keep")

        ctrl.close()
    }

    it("jvmFactoryCoversClosedProxyDispatchJavacStaticAliasMismatchLoadThisAndSlowInvoke") {
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? =
                "hook:$methodName:${args.firstOrNull()}"
        }

        val mod = DynamoModule(
            name = "JavacDispatchMod",
            packageName = "com.example.jdispatch",
            classes = listOf(
                DynamoClassDecl(
                    name = "JavacDispatchTarget",
                    packageName = "com.example.jdispatch",
                    methods = listOf(
                        DynamoMethodDecl(
                            "ping",
                            function = DynamoIrBuilder("JD_ping", "ping", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); loadParam(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "staticArityNoThis",
                            modifiers = setOf(DynamoModifier.STATIC),
                            function = DynamoIrBuilder("JD_static", "staticArityNoThis", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e")
                                val r = allocReg(DynamoType.I32)
                                val r10 = allocReg(DynamoType.I32)
                                val rOut = allocReg(DynamoType.I32)
                                loadParam(r, 0)
                                constI32(r10, 10)
                                addI64(rOut, r, r10)
                                ret(rOut)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "externHooked",
                            modifiers = setOf(DynamoModifier.EXTERN),
                            function = DynamoIrBuilder("JD_extern_id", "externHooked", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.Str).apply {
                                createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "unused"); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "aliasToStatic",
                            modifiers = setOf(DynamoModifier.EXTERN),
                            function = DynamoIrBuilder("JD_alias_static_id", "topLevelDouble", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 0); ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "aliasLoadThis",
                            modifiers = setOf(DynamoModifier.EXTERN),
                            function = DynamoIrBuilder("JD_alias_loadthis_id", "topLevelDouble", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                                createBlock("e")
                                val rT = allocReg(DynamoType.Ref("com.example.jdispatch.JavacDispatchTarget"))
                                val r = allocReg(DynamoType.I32)
                                loadThis(rT)
                                constI32(r, 0)
                                ret(r)
                            }.build()
                        )
                    )
                )
            ),
            functions = listOf(
                DynamoIrBuilder("topLevelDouble", "topLevelDouble", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                    createBlock("e")
                    val r = allocReg(DynamoType.I32)
                    val r2 = allocReg(DynamoType.I32)
                    val rOut = allocReg(DynamoType.I32)
                    loadParam(r, 0)
                    constI32(r2, 2)
                    mulI64(rOut, r, r2)
                    ret(rOut)
                }.build()
            )
        )

        val factory = JvmClassWrapperFactory()
        val clsDecl = mod.classes.single()

        // Closed controller dispatch via proxy call site (line 486)
        val closedCtrl = DynamoClassController(mod, hooks, DynamoExecutionTier.JVM_BYTECODE)
        val closedProxy = factory.wrapInterfaceOrClass(ClosedCallProxy::class.java, closedCtrl, clsDecl)
        closedCtrl.close()
        expect { closedProxy.ping(1) }.toThrow(IllegalStateException::class)

        // JVM_JAVAC dispatch paths: staticArityNoThis (558-564, 638), externHooked (543, 544, 645, controller 255), aliasToStatic (543, 558-564), aliasLoadThis (567, 638, controller 255)
        val javacCtrl = DynamoClassController(mod, hooks, DynamoExecutionTier.JVM_JAVAC)
        val proxy = factory.wrapInterfaceOrClass(JavacDispatchProxy::class.java, javacCtrl, clsDecl)
        expect(proxy.staticArityNoThis(5)).toBe(15)
        expect(proxy.externHooked(1)).toBe("hook:externHooked:1")
        expect(proxy.externHooked(2)).toBe("hook:externHooked:2")
        expect(proxy.aliasToStatic(21)).toBe(42)
        expect(proxy.aliasLoadThis(13)).toBe(26)

        javacCtrl.close()
        factory.close()
    }
}
