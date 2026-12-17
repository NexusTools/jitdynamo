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
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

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

@JestSuite
val jvmMetadataAndCacheSuite = jestSuite("JvmMetadataAndCacheTest") {
    it("testJvmTypeDescriptorAllVariants") {
        expect(JvmTypeDescriptor.toInternalName("Lcom.example.Foo;")).toBe("com/example/Foo")
        expect(JvmTypeDescriptor.toInternalName("com.example.Foo")).toBe("com/example/Foo")
        expect(JvmTypeDescriptor.toBinaryName("com/example/Foo")).toBe("com.example.Foo")

        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Void)).toBe("V")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Bool)).toBe("Z")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.I32)).toBe("I")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.I64)).toBe("J")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.F64)).toBe("D")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Str)).toBe("Ljava/lang/String;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Dynamic)).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Ref("com.example.Bar"))).toBe("Lcom/example/Bar;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Ref("[I"))).toBe("[I")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.ArrayOf(DynamoType.I64))).toBe("[J")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.ArrayOf(DynamoType.Void))).toBe("[Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.Bool))).toBe("Ljava/lang/Boolean;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I32))).toBe("Ljava/lang/Integer;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I64))).toBe("Ljava/lang/Long;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.F64))).toBe("Ljava/lang/Double;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.Void))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.Str))).toBe("Ljava/lang/String;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.ByRef(DynamoType.I64))).toBe("Ljava/lang/Object;")
        expect(
            JvmTypeDescriptor.descriptorOf(DynamoType.FunctionType(listOf(DynamoType.I64), DynamoType.Bool))
        ).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.I8)).toBe("B")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.U8)).toBe("I")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.I16)).toBe("S")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.F32)).toBe("F")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)))).toBe("Ljava/util/List;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))).toBe("Ljava/util/Map;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Tuple(listOf(DynamoType.I8, DynamoType.F32)))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.TypeVar("T", listOf(DynamoType.Ref("java.lang.Number"))))).toBe("Ljava/lang/Number;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.TypeVar("U"))).toBe("Ljava/lang/Object;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I8))).toBe("Ljava/lang/Byte;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.U8))).toBe("Ljava/lang/Integer;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.I16))).toBe("Ljava/lang/Short;")
        expect(JvmTypeDescriptor.descriptorOf(DynamoType.Nullable(DynamoType.F32))).toBe("Ljava/lang/Float;")

        expect(
            JvmTypeDescriptor.genericFieldSignature(DynamoType.MapOf(DynamoType.Str, DynamoType.I64))
        ).toBe("Ljava/util/Map<Ljava/lang/String;Ljava/lang/Long;>;")
        expect(
            JvmTypeDescriptor.genericFieldSignature(DynamoType.GenericRef("java.util.List", listOf(DynamoType.I32)))
        ).toBe("Ljava/util/List<Ljava/lang/Integer;>;")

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
            expect(JvmDynamoRuntimeSupport.deserializeType(JvmDynamoRuntimeSupport.serializeType(t))).toEqual(t)
        }

        expect(
            JvmTypeDescriptor.methodDescriptor(
                listOf(DynamoType.Void, DynamoType.I64, DynamoType.ArrayOf(DynamoType.I32)),
                DynamoType.Void
            )
        ).toBe("(Ljava/lang/Object;J[I)V")
        expect(JvmTypeDescriptor.descriptorSlotSize("V")).toBe(0)
        expect(JvmTypeDescriptor.descriptorSlotSize("J")).toBe(2)
        expect(JvmTypeDescriptor.descriptorSlotSize("D")).toBe(2)
        expect(JvmTypeDescriptor.descriptorSlotSize("Ljava/lang/String;")).toBe(1)

        expect(JvmTypeDescriptor.inferConstantType(true)).toEqual(DynamoType.Bool)
        expect(JvmTypeDescriptor.inferConstantType(7.toByte())).toEqual(DynamoType.I32)
        expect(JvmTypeDescriptor.inferConstantType(9.toShort())).toEqual(DynamoType.I32)
        expect(JvmTypeDescriptor.inferConstantType(42)).toEqual(DynamoType.I32)
        expect(JvmTypeDescriptor.inferConstantType(99L)).toEqual(DynamoType.I64)
        expect(JvmTypeDescriptor.inferConstantType(1.5f)).toEqual(DynamoType.F64)
        expect(JvmTypeDescriptor.inferConstantType(2.5)).toEqual(DynamoType.F64)
        expect(JvmTypeDescriptor.inferConstantType("hi")).toEqual(DynamoType.Str)
        expect(JvmTypeDescriptor.inferConstantType(null)).toEqual(DynamoType.Dynamic)

        expect(JvmTypeDescriptor.boxedInternalName(DynamoType.Bool)).toBe("java/lang/Boolean")
        expect(JvmTypeDescriptor.boxedInternalName(DynamoType.I32)).toBe("java/lang/Integer")
        expect(JvmTypeDescriptor.boxedInternalName(DynamoType.I64)).toBe("java/lang/Long")
        expect(JvmTypeDescriptor.boxedInternalName(DynamoType.F64)).toBe("java/lang/Double")
        expect(JvmTypeDescriptor.boxedInternalName(DynamoType.Str)).toBeNull()
    }

    it("testJvmConstantPoolBuilderEntriesResolutionAndSerialization") {
        val cp = JvmConstantPoolBuilder()
        val uAscii = cp.addUtf8("abc")
        val uZero = cp.addUtf8("a\u0000b\u00E9\u4E2D")
        expect(cp.addUtf8("abc")).toBe(uAscii)
        expect(uZero).not.toBe(uAscii)

        val fIdx = cp.addFloat(3.25f)
        expect(cp.addFloat(3.25f)).toBe(fIdx)
        val lIdx = cp.addLong(1234567890123L)
        expect(cp.entryAt(lIdx + 1)).toBeNull()
        val dIdx = cp.addDouble(2.71828)
        expect(cp.entryAt(dIdx + 1)).toBeNull()

        val fieldIdx = cp.addFieldref("com.example.A", "x", "I")
        val methodIdx = cp.addMethodref("com.example.A", "m", "()V")
        val ifaceMethodIdx = cp.addInterfaceMethodref("com.example.I", "im", "(J)D")
        val mhIdx = cp.addMethodHandle(JvmConstantPoolBuilder.RefKind.INVOKE_STATIC, methodIdx)
        expect(cp.addMethodHandle(JvmConstantPoolBuilder.RefKind.INVOKE_STATIC, methodIdx)).toBe(mhIdx)
        val mtIdx = cp.addMethodType("(I)Ljava/lang/String;")
        expect(cp.addMethodType("(I)Ljava/lang/String;")).toBe(mtIdx)

        val indyIdx = cp.addInvokeDynamic(
            bsmOwnerInternalName = "com/example/BsmIface",
            bsmMethodName = "bsm",
            bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;IJFD)Ljava/lang/invoke/CallSite;",
            bsmArguments = listOf("tag", 7, 88L, 1.5f, 9.25),
            callSiteName = "dynCall",
            callSiteDescriptor = "(I)V",
            bsmOwnerIsInterface = true
        )
        expect(cp.resolveInvokeDynamicInfo(indyIdx)).toEqual("dynCall" to "(I)V")
        expect(cp.resolveInvokeDynamicInfo(fieldIdx)).toBeNull()
        expect(cp.resolveClassInternalName(uAscii)).toBeNull()
        expect(cp.resolveMemberInfo(uAscii)).toBeNull()
        expect(cp.resolveMemberInfo(fieldIdx)).toEqual(Triple("com/example/A", "x", "I"))
        expect(cp.resolveMemberInfo(ifaceMethodIdx)).toEqual(Triple("com/example/I", "im", "(J)D"))

        val bsm1 = JvmConstantPoolBuilder.BootstrapMethodEntry(mhIdx, intArrayOf(1, 2))
        val bsm2 = JvmConstantPoolBuilder.BootstrapMethodEntry(mhIdx, intArrayOf(1, 2))
        val bsm3 = JvmConstantPoolBuilder.BootstrapMethodEntry(mhIdx, intArrayOf(1, 3))
        expect(bsm1).toEqual(bsm1)
        expect(bsm1).toEqual(bsm2)
        expect(bsm2.hashCode()).toBe(bsm1.hashCode())
        expect(bsm1).not.toEqual(bsm3)
        expect(bsm1.equals("not-a-bsm")).toBe(false)

        expect {
            cp.addInvokeDynamic(
                bsmOwnerInternalName = "com/example/Bsm",
                bsmMethodName = "bsm",
                bsmDescriptor = "()V",
                bsmArguments = listOf(Any()),
                callSiteName = "bad",
                callSiteDescriptor = "()V"
            )
        }.toThrow(IllegalArgumentException::class)

        expect(cp.count > 10).toBe(true)
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        cp.writeTo(out)
        out.flush()
        expect(baos.size() > 30).toBe(true)
    }

    it("testJvmBytecodeCacheKeyingAllIrTypesAndDirectMapApis") {
        val cache = JvmBytecodeCache()
        expect(cache.size).toBe(0)
        expect(cache.getClassBytes("missing-key")).toBeNull()
        expect(cache.missCount).toBe(1L)

        cache.putClassBytes("k1", mapOf("A" to byteArrayOf(1, 2, 3)))
        expect(cache.size).toBe(1)
        expect(cache.getClassBytes("k1")!!.getValue("A").size).toBe(3)
        expect(cache.hitCount).toBe(1L)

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
        expect(fnKey2).toBe(fnKey1)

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
        expect(modKey2).not.toBe(modKey1)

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
        expect(cache.computeFunctionKey(typedFn)).not.toBe(fnKey1)

        cache.clear()
        expect(cache.size).toBe(0)
        expect(cache.hitCount).toBe(0L)
        expect(cache.missCount).toBe(0L)
    }

    it("testClassLoaderHooksContextCompiledModuleAndEngineApis") {
        val hooksA = MinimalMetadataHooks()
        val hooksB = MinimalMetadataHooks()

        val token = JvmHooksContext.registerToken(hooksA)
        expect(JvmHooksContext.getHooksByToken(token)).toBe(hooksA)
        expect(JvmHooksContext.requireHooksByToken(token)).toBe(hooksA)
        JvmHooksContext.registerToken(999999L, hooksB)
        expect(JvmHooksContext.requireHooksByToken(999999L)).toBe(hooksB)
        expect(JvmHooksContext.unregisterToken(token)).toBe(hooksA)
        expect(JvmHooksContext.unregisterToken(999999L)).toBe(hooksB)
        expect(JvmHooksContext.getHooksByToken(token)).toBeNull()
        expect { JvmHooksContext.requireHooksByToken(token) }.toThrow(DynamoException::class)

        expect(JvmHooksContext.getModuleContext(null as ClassLoader?)).toBeNull()
        expect(JvmHooksContext.currentReceiver()).toBeNull()
        JvmHooksContext.withReceiver("recv") {
            expect(JvmHooksContext.currentReceiver()).toBe("recv")
            JvmHooksContext.withReceiver(null) {
                expect(JvmHooksContext.currentReceiver()).toBeNull()
            }
            expect(JvmHooksContext.currentReceiver()).toBe("recv")
        }
        expect(JvmHooksContext.currentReceiver()).toBeNull()

        JvmHooksContext.withHooks(hooksA) {
            expect(JvmHooksContext.resolveHooks(MinimalMetadataHooks::class.java)).toBe(hooksA)
        }
        expect {
            JvmHooksContext.resolveHooks(MinimalMetadataHooks::class.java)
        }.toThrow(DynamoException::class)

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
        expect(compiledSingle.invocationCount).toBe(0L)
        expect(compiledSingle.backEdgeCount).toBe(0L)
        expect(compiledSingle.invoke(arrayOf(10L))).toBe(11L)
        expect(compiledSingle.invocationCount).toBe(1L)
        expect(compiledSingle.tier).toBe(DynamoExecutionTier.JVM_BYTECODE)

        val mod = DynamoModule(
            name = "ModApis",
            packageName = "com.example.apis",
            functions = listOf(fn)
        )
        val compiledMod = engine.compileModule(mod, hooksA)
        expect(compiledMod.getFunction("nonexistent")).toBeNull()
        expect { compiledMod.invokeFunction("nonexistent") }.toThrow(NoSuchElementException::class)
        expect(compiledMod.executeTopLevelInit()).toBe(Unit)

        // DynamoClassLoader inspection APIs
        val loader = compiledMod.classLoader
        val firstClassName = compiledMod.loadedClasses.keys.first()
        expect(loader.getDefinedClass(firstClassName)).toBeNotNull()
        expect(loader.getClassBytes(firstClassName)).toBeNotNull()
        val resourcePath = firstClassName.replace('.', '/') + ".class"
        loader.getResourceAsStream(resourcePath).use { stream ->
            expect(stream).toBeNotNull()
            expect(stream!!.readBytes().isNotEmpty()).toBe(true)
        }
        expect(loader.getResourceAsStream("com/example/missing/DoesNotExist.class")).toBeNull()
        expect(loader.getResourceAsStream("nonexistent-resource.txt")).toBeNull()

        // JvmJavaSourceCompiler clearCache & cache stats
        val compiler = JvmJavaSourceCompiler()
        val src = mapOf("com.example.jc.Ping" to "package com.example.jc; public class Ping { public static int ok() { return 7; } }")
        compiler.compile(src)
        expect(compiler.compilationCount).toBe(1L)
        expect(compiler.cacheHitCount).toBe(0L)
        expect(compiler.cacheSize).toBe(1)
        compiler.compile(src)
        expect(compiler.cacheHitCount).toBe(1L)
        compiler.clearCache()
        expect(compiler.cacheSize).toBe(0)

        // Engine clearCache after Java compiler initialization
        engine.compileJavaSources(src)
        engine.clearCache()
    }
}
