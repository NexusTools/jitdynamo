package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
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
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class MinimalMetadataHooks : DynamoRuntimeHooks {
    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = null
    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = null
    override fun dynamicConcat(left: Any?, right: Any?): Any? = "$left$right"
    override fun isTruthy(value: Any?): Boolean = value != null && value != false && value != 0L
    override fun typeOf(value: Any?): String = value?.javaClass?.simpleName ?: "null"
    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean = false
    override fun cast(value: Any?, targetType: DynamoType): Any? = value
    override fun getProperty(target: Any?, name: String): Any? = null
    override fun setProperty(target: Any?, name: String, value: Any?) = Unit
    override fun deleteProperty(target: Any?, name: String): Boolean = false
    override fun getIndex(target: Any?, index: Any?): Any? = null
    override fun setIndex(target: Any?, index: Any?, value: Any?) = Unit
    override fun deleteIndex(target: Any?, index: Any?): Boolean = false
    override fun getStatic(ownerAndMember: String): Any? = null
    override fun setStatic(ownerAndMember: String, value: Any?) = Unit
    override fun callDirect(functionName: String, args: Array<Any?>): Any? = null
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? = null
    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = null
    override fun construct(callee: Any?, args: Array<Any?>): Any? = null
    override fun newObject(className: String?): Any = Any()
    override fun newArray(elements: Array<Any?>): Any = elements
    override fun newInstance(className: String, args: Array<Any?>): Any = Any()
    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = executor
    override fun allocCell(initialValue: Any?): Any = initialValue ?: Any()
    override fun loadCell(cell: Any?): Any? = cell
    override fun storeCell(cell: Any?, value: Any?) = Unit
    override fun loadEnv(name: String): Any? = null
    override fun storeEnv(name: String, value: Any?) = Unit
    override fun defineEnv(name: String, value: Any?) = Unit
    override fun wrapException(throwable: Throwable): Any? = throwable
    override fun toThrowable(value: Any?): Throwable = value as? Throwable ?: RuntimeException(value.toString())
    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean = true
    override fun awaitValue(value: Any?): Any? = value
}

class JvmMetadataAndCacheTest {
    @Test
    fun testJvmTypeDescriptorAllVariants() {
        assertEquals("com/example/Foo", JvmTypeDescriptor.toInternalName("Lcom.example.Foo;"))
        assertEquals("com/example/Foo", JvmTypeDescriptor.toInternalName("com.example.Foo"))
        assertEquals("com.example.Foo", JvmTypeDescriptor.toBinaryName("com/example/Foo"))

        assertEquals("V", JvmTypeDescriptor.descriptorOf(DynamoType.Void))
        assertEquals("Z", JvmTypeDescriptor.descriptorOf(DynamoType.Bool))
        assertEquals("I", JvmTypeDescriptor.descriptorOf(DynamoType.I32))
        assertEquals("J", JvmTypeDescriptor.descriptorOf(DynamoType.I64))
        assertEquals("D", JvmTypeDescriptor.descriptorOf(DynamoType.F64))
        assertEquals("Ljava/lang/String;", JvmTypeDescriptor.descriptorOf(DynamoType.Str))
        assertEquals("Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.Dynamic))
        assertEquals("Lcom/example/Bar;", JvmTypeDescriptor.descriptorOf(DynamoType.Ref("com.example.Bar")))
        assertEquals("[I", JvmTypeDescriptor.descriptorOf(DynamoType.Ref("[I")))
        assertEquals("[J", JvmTypeDescriptor.descriptorOf(DynamoType.ArrayOf(DynamoType.I64)))
        assertEquals("[Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.ArrayOf(DynamoType.Void)))
        assertEquals("Ljava/lang/Boolean;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.Bool)))
        assertEquals("Ljava/lang/Integer;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I32)))
        assertEquals("Ljava/lang/Long;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I64)))
        assertEquals("Ljava/lang/Double;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.F64)))
        assertEquals("Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.Void)))
        assertEquals("Ljava/lang/String;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.Str)))
        assertEquals("Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.ByRef(DynamoType.I64)))
        assertEquals(
            "Ljava/lang/Object;",
            JvmTypeDescriptor.descriptorOf(DynamoType.FunctionType(listOf(DynamoType.I64), DynamoType.Bool))
        )
        assertEquals("B", JvmTypeDescriptor.descriptorOf(DynamoType.I8))
        assertEquals("I", JvmTypeDescriptor.descriptorOf(DynamoType.U8))
        assertEquals("S", JvmTypeDescriptor.descriptorOf(DynamoType.I16))
        assertEquals("F", JvmTypeDescriptor.descriptorOf(DynamoType.F32))
        assertEquals("Ljava/util/List;", JvmTypeDescriptor.descriptorOf(DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str))))
        assertEquals("Ljava/util/Map;", JvmTypeDescriptor.descriptorOf(DynamoType.MapOf(DynamoType.Str, DynamoType.I64)))
        assertEquals("Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str))))
        assertEquals("Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.Tuple(listOf(DynamoType.I8, DynamoType.F32))))
        assertEquals("Ljava/lang/Number;", JvmTypeDescriptor.descriptorOf(DynamoType.TypeVar("T", listOf(DynamoType.Ref("java.lang.Number")))))
        assertEquals("Ljava/lang/Object;", JvmTypeDescriptor.descriptorOf(DynamoType.TypeVar("U")))
        assertEquals("Ljava/lang/Byte;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I8)))
        assertEquals("Ljava/lang/Integer;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.U8)))
        assertEquals("Ljava/lang/Short;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I16)))
        assertEquals("Ljava/lang/Float;", JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.F32)))

        assertEquals(
            "Ljava/util/Map<Ljava/lang/String;Ljava/lang/Long;>;",
            JvmTypeDescriptor.genericFieldSignature(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
        )
        assertEquals(
            "Ljava/util/List<Ljava/lang/Integer;>;",
            JvmTypeDescriptor.genericFieldSignature(DynamoType.GenericRef("java.util.List", listOf(DynamoType.I32)))
        )

        val roundTripTypes = listOf(
            DynamoType.Void, DynamoType.Bool, DynamoType.I8, DynamoType.U8, DynamoType.I16,
            DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64, DynamoType.Str,
            DynamoType.Dynamic, DynamoType.Ref("com.example.Foo"),
            DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)),
            DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)),
            DynamoType.ArrayOf(DynamoType.I16),
            DynamoType.MapOf(DynamoType.Str, DynamoType.F32),
            DynamoType.Tuple(listOf(DynamoType.I8, DynamoType.Bool)),
            DynamoType.Nullable(DynamoType.I16),
            DynamoType.ByRef(DynamoType.U8),
            DynamoType.TypeVar("T", listOf(DynamoType.Ref("java.lang.Comparable"))),
            DynamoType.FunctionType(listOf(DynamoType.I8), DynamoType.F32, isAsync = true)
        )
        for (t in roundTripTypes) {
            assertEquals(t, JvmDynamoRuntimeSupport.deserializeType(JvmDynamoRuntimeSupport.serializeType(t)))
        }

        assertEquals(
            "(Ljava/lang/Object;J[I)V",
            JvmTypeDescriptor.methodDescriptor(
                listOf(DynamoType.Void, DynamoType.I64, DynamoType.ArrayOf(DynamoType.I32)),
                DynamoType.Void
            )
        )
        assertEquals(0, JvmTypeDescriptor.descriptorSlotSize("V"))
        assertEquals(2, JvmTypeDescriptor.descriptorSlotSize("J"))
        assertEquals(2, JvmTypeDescriptor.descriptorSlotSize("D"))
        assertEquals(1, JvmTypeDescriptor.descriptorSlotSize("Ljava/lang/String;"))

        assertEquals(DynamoType.Bool, JvmTypeDescriptor.inferConstantType(true))
        assertEquals(DynamoType.I32, JvmTypeDescriptor.inferConstantType(7.toByte()))
        assertEquals(DynamoType.I32, JvmTypeDescriptor.inferConstantType(9.toShort()))
        assertEquals(DynamoType.I32, JvmTypeDescriptor.inferConstantType(42))
        assertEquals(DynamoType.I64, JvmTypeDescriptor.inferConstantType(99L))
        assertEquals(DynamoType.F64, JvmTypeDescriptor.inferConstantType(1.5f))
        assertEquals(DynamoType.F64, JvmTypeDescriptor.inferConstantType(2.5))
        assertEquals(DynamoType.Str, JvmTypeDescriptor.inferConstantType("hi"))
        assertEquals(DynamoType.Dynamic, JvmTypeDescriptor.inferConstantType(null))

        assertEquals("java/lang/Boolean", JvmTypeDescriptor.boxedInternalName(DynamoType.Bool))
        assertEquals("java/lang/Integer", JvmTypeDescriptor.boxedInternalName(DynamoType.I32))
        assertEquals("java/lang/Long", JvmTypeDescriptor.boxedInternalName(DynamoType.I64))
        assertEquals("java/lang/Double", JvmTypeDescriptor.boxedInternalName(DynamoType.F64))
        assertNull(JvmTypeDescriptor.boxedInternalName(DynamoType.Str))
    }

    @Test
    fun testJvmConstantPoolBuilderEntriesResolutionAndSerialization() {
        val cp = JvmConstantPoolBuilder()
        val uAscii = cp.addUtf8("abc")
        val uZero = cp.addUtf8("a\u0000b\u00E9\u4E2D")
        assertEquals(uAscii, cp.addUtf8("abc"))
        assertNotEquals(uAscii, uZero)

        val fIdx = cp.addFloat(3.25f)
        assertEquals(fIdx, cp.addFloat(3.25f))
        val lIdx = cp.addLong(1234567890123L)
        assertNull(cp.entryAt(lIdx + 1))
        val dIdx = cp.addDouble(2.71828)
        assertNull(cp.entryAt(dIdx + 1))

        val fieldIdx = cp.addFieldref("com.example.A", "x", "I")
        val methodIdx = cp.addMethodref("com.example.A", "m", "()V")
        val ifaceMethodIdx = cp.addInterfaceMethodref("com.example.I", "im", "(J)D")
        val mhIdx = cp.addMethodHandle(JvmConstantPoolBuilder.RefKind.INVOKE_STATIC, methodIdx)
        assertEquals(mhIdx, cp.addMethodHandle(JvmConstantPoolBuilder.RefKind.INVOKE_STATIC, methodIdx))
        val mtIdx = cp.addMethodType("(I)Ljava/lang/String;")
        assertEquals(mtIdx, cp.addMethodType("(I)Ljava/lang/String;"))

        val indyIdx = cp.addInvokeDynamic(
            bsmOwnerInternalName = "com/example/BsmIface",
            bsmMethodName = "bsm",
            bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;IJFD)Ljava/lang/invoke/CallSite;",
            bsmArguments = listOf("tag", 7, 88L, 1.5f, 9.25),
            callSiteName = "dynCall",
            callSiteDescriptor = "(I)V",
            bsmOwnerIsInterface = true
        )
        assertEquals("dynCall" to "(I)V", cp.resolveInvokeDynamicInfo(indyIdx))
        assertNull(cp.resolveInvokeDynamicInfo(fieldIdx))
        assertNull(cp.resolveClassInternalName(uAscii))
        assertNull(cp.resolveMemberInfo(uAscii))
        assertEquals(Triple("com/example/A", "x", "I"), cp.resolveMemberInfo(fieldIdx))
        assertEquals(Triple("com/example/I", "im", "(J)D"), cp.resolveMemberInfo(ifaceMethodIdx))

        val bsm1 = JvmConstantPoolBuilder.BootstrapMethodEntry(mhIdx, intArrayOf(1, 2))
        val bsm2 = JvmConstantPoolBuilder.BootstrapMethodEntry(mhIdx, intArrayOf(1, 2))
        val bsm3 = JvmConstantPoolBuilder.BootstrapMethodEntry(mhIdx, intArrayOf(1, 3))
        assertEquals(bsm1, bsm1)
        assertEquals(bsm1, bsm2)
        assertEquals(bsm1.hashCode(), bsm2.hashCode())
        assertNotEquals(bsm1, bsm3)
        assertFalse(bsm1.equals("not-a-bsm"))

        assertFailsWith<IllegalArgumentException> {
            cp.addInvokeDynamic(
                bsmOwnerInternalName = "com/example/Bsm",
                bsmMethodName = "bsm",
                bsmDescriptor = "()V",
                bsmArguments = listOf(Any()),
                callSiteName = "bad",
                callSiteDescriptor = "()V"
            )
        }

        assertTrue(cp.count > 10)
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        cp.writeTo(out)
        out.flush()
        assertTrue(baos.size() > 30)
    }

    @Test
    fun testJvmBytecodeCacheKeyingAllIrTypesAndDirectMapApis() {
        val cache = JvmBytecodeCache()
        assertEquals(0, cache.size)
        assertNull(cache.getClassBytes("missing-key"))
        assertEquals(1L, cache.missCount)

        cache.putClassBytes("k1", mapOf("A" to byteArrayOf(1, 2, 3)))
        assertEquals(1, cache.size)
        assertEquals(3, cache.getClassBytes("k1")!!.getValue("A").size)
        assertEquals(1L, cache.hitCount)

        val fn = DynamoIrBuilder(
            id = "richFn",
            name = "richFn",
            params = listOf(
                DynamoParamDecl(
                    name = "p0",
                    type = DynamoType.Nullable(DynamoType.I64),
                    defaultValueFunctionId = "defFn",
                    isVariadic = true,
                    isByRef = true,
                    annotations = listOf(DynamoAnnotation("com.example.Ann", mapOf("k" to 12.toShort())))
                ),
                DynamoParamDecl(
                    name = "p1",
                    type = DynamoType.FunctionType(listOf(DynamoType.Bool, DynamoType.I32), DynamoType.F64, isAsync = true)
                )
            ),
            returnType = DynamoType.ArrayOf(DynamoType.ByRef(DynamoType.Str)),
            isAsync = true,
            isGenerator = false,
            captureNames = listOf("cap"),
            captureIsByRef = booleanArrayOf(true)
        ).apply {
            val b0 = createBlock("entry")
            val b1 = createBlock("done")
            val r = allocReg(DynamoType.Ref("com.example.Custom"))
            constStr(r, "v", line = 1)
            jump(b1)
            switchToBlock(b1)
            retVoid()
            addTryRegion(b0, b0, b1, finallyBlock = b1, catchReg = r, catchTypeFqn = "Err")
        }.build()

        val fnKey1 = cache.computeFunctionKey(fn)
        val fnKey2 = cache.computeFunctionKey(fn)
        assertEquals(fnKey1, fnKey2)

        val iface = DynamoInterfaceDecl(
            name = "RichIface",
            packageName = "com.example.rich",
            superInterfaces = listOf("java.lang.Runnable"),
            constants = mapOf("C_BYTE" to 3.toByte(), "C_FLOAT" to 1.25f, "C_BOOL" to true, "C_OBJ" to Any()),
            annotations = listOf(DynamoAnnotation("com.example.Tag"))
        )
        val cls = DynamoClassDecl(
            name = "RichClass",
            packageName = "com.example.rich",
            superClass = "java.lang.Object",
            interfaces = listOf("com.example.rich.RichIface"),
            modifiers = setOf(DynamoModifier.FINAL),
            typeParameters = listOf("T"),
            fields = listOf(
                DynamoFieldDecl(
                    name = "f",
                    type = DynamoType.ByRef(DynamoType.Dynamic),
                    visibility = DynamoVisibility.PROTECTED,
                    modifiers = setOf(DynamoModifier.READONLY),
                    initialValue = null,
                    hasExplicitInitializer = false,
                    getterFunctionId = "getF",
                    setterFunctionId = "setF",
                    annotations = listOf(DynamoAnnotation("com.example.FAnn", mapOf("d" to 2.5, "l" to 9L)))
                )
            ),
            staticFields = listOf(
                DynamoFieldDecl("sf", DynamoType.I32, DynamoVisibility.INTERNAL, setOf(DynamoModifier.STATIC), initialValue = 5, hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(DynamoVisibility.PUBLIC, fn, superArgCount = 0, annotations = listOf(DynamoAnnotation("com.example.CAnn")))),
            methods = listOf(DynamoMethodDecl("m", DynamoVisibility.PUBLIC, function = fn)),
            staticMethods = listOf(DynamoMethodDecl("sm", DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), function = fn)),
            constants = mapOf("VER" to 1L),
            annotations = listOf(DynamoAnnotation("com.example.ClsAnn"))
        )
        val en = DynamoEnumDecl(
            name = "RichEnum",
            packageName = "com.example.rich",
            backingType = DynamoType.Str,
            interfaces = listOf("java.io.Serializable"),
            entries = listOf(DynamoEnumEntryDecl("A", "alpha")),
            constants = mapOf("E" to "val"),
            annotations = listOf(DynamoAnnotation("com.example.EAnn"))
        )
        val mod = DynamoModule(
            name = "RichMod",
            packageName = "com.example.rich",
            sourceFile = "Rich.dyn",
            interfaces = listOf(iface),
            classes = listOf(cls),
            enums = listOf(en),
            functions = listOf(fn),
            topLevelInit = fn,
            constants = mapOf("M_CONST" to "hello"),
            exports = listOf("richFn"),
            metadata = mapOf("lang" to "test")
        )
        val modKey1 = cache.computeModuleKey(mod)
        val modKey2 = cache.computeModuleKey(mod.copy(name = "RichMod2"))
        assertNotEquals(modKey1, modKey2)

        val typedFn = fn.copy(
            id = "typedTypes",
            registerCount = 9,
            registerTypes = listOf(
                DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.F32,
                DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)),
                DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)),
                DynamoType.MapOf(DynamoType.Str, DynamoType.I64),
                DynamoType.Tuple(listOf(DynamoType.I8, DynamoType.F32)),
                DynamoType.TypeVar("T", listOf(DynamoType.Ref("java.lang.Object")))
            )
        )
        assertNotEquals(fnKey1, cache.computeFunctionKey(typedFn))

        cache.clear()
        assertEquals(0, cache.size)
        assertEquals(0L, cache.hitCount)
        assertEquals(0L, cache.missCount)
    }

    @Test
    fun testClassLoaderHooksContextCompiledModuleAndEngineApis() {
        val hooksA = MinimalMetadataHooks()
        val hooksB = MinimalMetadataHooks()

        val token = JvmHooksContext.registerToken(hooksA)
        assertSame(hooksA, JvmHooksContext.getHooksByToken(token))
        assertSame(hooksA, JvmHooksContext.requireHooksByToken(token))
        JvmHooksContext.registerToken(999999L, hooksB)
        assertSame(hooksB, JvmHooksContext.requireHooksByToken(999999L))
        assertSame(hooksA, JvmHooksContext.unregisterToken(token))
        assertSame(hooksB, JvmHooksContext.unregisterToken(999999L))
        assertNull(JvmHooksContext.getHooksByToken(token))
        assertFailsWith<IllegalStateException> { JvmHooksContext.requireHooksByToken(token) }

        assertNull(JvmHooksContext.getModuleContext(null as ClassLoader?))
        assertNull(JvmHooksContext.currentReceiver())
        JvmHooksContext.withReceiver("recv") {
            assertEquals("recv", JvmHooksContext.currentReceiver())
            JvmHooksContext.withReceiver(null) {
                assertNull(JvmHooksContext.currentReceiver())
            }
            assertEquals("recv", JvmHooksContext.currentReceiver())
        }
        assertNull(JvmHooksContext.currentReceiver())

        JvmHooksContext.withHooks(hooksA) {
            assertSame(hooksA, JvmHooksContext.resolveHooks(JvmMetadataAndCacheTest::class.java))
        }
        assertFailsWith<IllegalStateException> {
            JvmHooksContext.resolveHooks(JvmMetadataAndCacheTest::class.java)
        }

        val engine = JvmDynamoEngine(DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE))
        val fn = DynamoIrBuilder("singleAdd", "singleAdd", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            loadParam(r, 0)
            constI64(one, 1L)
            addI64(r, r, one)
            ret(r)
        }.build()

        val compiledSingle = engine.compileFunction(fn, hooksA) as JvmCompiledFunction
        assertEquals(0L, compiledSingle.invocationCount)
        assertEquals(0L, compiledSingle.backEdgeCount)
        assertEquals(11L, compiledSingle.invoke(arrayOf(10L)))
        assertEquals(1L, compiledSingle.invocationCount)
        assertEquals(DynamoExecutionTier.JVM_BYTECODE, compiledSingle.tier)

        val mod = DynamoModule(
            name = "ModApis",
            packageName = "com.example.apis",
            functions = listOf(fn)
        )
        val compiledMod = engine.compileModule(mod, hooksA)
        assertNull(compiledMod.getFunction("nonexistent"))
        assertFailsWith<NoSuchElementException> { compiledMod.invokeFunction("nonexistent") }
        assertEquals(Unit, compiledMod.executeTopLevelInit())

        // DynamoClassLoader inspection APIs
        val loader = compiledMod.classLoader
        val firstClassName = compiledMod.loadedClasses.keys.first()
        assertNotNull(loader.getDefinedClass(firstClassName))
        assertNotNull(loader.getClassBytes(firstClassName))
        val resourcePath = firstClassName.replace('.', '/') + ".class"
        loader.getResourceAsStream(resourcePath).use { stream ->
            assertNotNull(stream)
            assertTrue(stream.readBytes().isNotEmpty())
        }
        assertNull(loader.getResourceAsStream("com/example/missing/DoesNotExist.class"))
        assertNull(loader.getResourceAsStream("nonexistent-resource.txt"))

        // JvmJavaSourceCompiler clearCache & cache stats
        val compiler = JvmJavaSourceCompiler()
        val src = mapOf("com.example.jc.Ping" to "package com.example.jc; public class Ping { public static int ok() { return 7; } }")
        compiler.compile(src)
        assertEquals(1L, compiler.compilationCount)
        assertEquals(0L, compiler.cacheHitCount)
        assertEquals(1, compiler.cacheSize)
        compiler.compile(src)
        assertEquals(1L, compiler.cacheHitCount)
        compiler.clearCache()
        assertEquals(0, compiler.cacheSize)

        // Engine clearCache after Java compiler initialization
        engine.compileJavaSources(src)
        engine.clearCache()
    }
}
