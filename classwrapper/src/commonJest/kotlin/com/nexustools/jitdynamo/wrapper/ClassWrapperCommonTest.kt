package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoExportKind
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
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
import com.nexustools.jitdynamo.ir.DynamoReExportDecl
import com.nexustools.jitdynamo.ir.DynamoReflectionMetadata
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoSourceSpan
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

private class CommonWrapperTestHooks : DynamoRuntimeHooks {
    val directCalls = ArrayList<String>()
    val methodCalls = ArrayList<String>()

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
    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        directCalls.add(functionName)
        return "direct:$functionName:${args.size}"
    }
    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        methodCalls.add(methodName)
        return "method:$methodName:${args.size}"
    }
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
val classWrapperCommonSuite = jestSuite("ClassWrapperCommonTest") {
    it("instanceHandleAndControllerWorkOnInterpreterTier") {
        val hooks = CommonWrapperTestHooks()

        val mapBacking = linkedMapOf<String, Any?>("k" to 10)
        val mapHandle = DynamoInstanceHandle("MapBox", hooks, backingObject = mapBacking)
        expect(mapHandle.unwrap()).toBe(mapBacking)
        expect(mapHandle.readProperty("k")).toBe(10)
        mapHandle.writeProperty("k", 25)
        expect(mapBacking["k"]).toBe(25)
        expect(mapHandle.invokeMethod("ping", 1, 2)).toBe("method:ping:2")
        expect(hooks.methodCalls.contains("ping")).toBe(true)

        val slotHandle = DynamoInstanceHandle("SlotBox", hooks)
        expect(slotHandle.unwrap()).toBe(slotHandle)
        slotHandle.writeProperty("x", 42L)
        expect(slotHandle.readProperty("x")).toBe(42L)
        expect(slotHandle.readDynamoSlot(999)).toBeNull()
        slotHandle.writeDynamoSlot(999, "ignored")

        val enumStaticFn = DynamoIrBuilder("MyEnum_make", "make", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            constI64(r0, 123L)
            ret(r0)
        }.build()

        val clsStaticFn = DynamoIrBuilder("Box_version", "version", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            constI64(r0, 77L)
            ret(r0)
        }.build()

        val clsMethodFn = DynamoIrBuilder(
            "Box_getVal",
            "getVal",
            params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Dynamic)
            val rDelta = allocReg(DynamoType.I64)
            val rField = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            loadThis(rThis)
            loadParam(rDelta, 0)
            getField(rField, rThis, "v")
            addI64(rSum, rField, rDelta)
            ret(rSum)
        }.build()

        val topInitFn = DynamoIrBuilder("__init", "__init", returnType = DynamoType.I64).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            constI64(r0, 1L)
            ret(r0)
        }.build()

        val module = DynamoModule(
            name = "CommonKit",
            packageName = "com.example.common",
            enums = listOf(
                DynamoEnumDecl(
                    name = "MyEnum",
                    packageName = "com.example.common",
                    entries = listOf(DynamoEnumEntryDecl("A")),
                    staticMethods = listOf(DynamoMethodDecl("make", function = enumStaticFn))
                )
            ),
            classes = listOf(
                DynamoClassDecl(
                    name = "Box",
                    packageName = "com.example.common",
                    fields = listOf(DynamoFieldDecl("v", DynamoType.I64)),
                    methods = listOf(DynamoMethodDecl("getVal", function = clsMethodFn)),
                    staticMethods = listOf(DynamoMethodDecl("version", function = clsStaticFn))
                )
            ),
            topLevelInit = topInitFn
        )

        val controller = DynamoClassController(module, hooks, DynamoExecutionTier.INTERPRETER)
        expect(DynamoExecutionTier.INTERPRETER in controller.supportedTiers()).toBe(true)
        expect(controller.invokeStatic("Box", "version")).toBe(77L)
        expect(controller.invokeStatic("MyEnum", "make")).toBe(123L)
        expect(controller.invokeStatic("Other", "foo", arrayOf("arg"))).toBe("direct:Other.foo:1")
        expect(controller.compiledModule.executeTopLevelInit()).toBe(1L)

        val inst = controller.createInstanceHandle("Box")
        controller.writeDynamicProperty(inst, "v", 10L)
        expect(controller.invokeDynamicMethod(inst, "getVal", 5L)).toBe(15L)
        expect(controller.invokeMethod(inst, "missingMethod", arrayOf(9))).toBe("method:missingMethod:1")

        val nativeInfo = controller.exportNativeCodeInfo()
        expect(nativeInfo).toBeNotNull()
        expect(nativeInfo.tier).toBe(DynamoExecutionTier.INTERPRETER)
    }

    it("instanceHandleUsesCollisionFreeTransitionShapesPassesThisToHooksAndControllerCloses") {
        val observedTargets = ArrayList<Any?>()
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun getProperty(target: Any?, name: String): Any? {
                observedTargets.add(target)
                return super.getProperty(target, name)
            }
        }

        // Hash-colliding class names ("Aa".hashCode() == "BB".hashCode() == 2112) must get distinct root shapes
        val collideA = DynamoInstanceHandle("Aa", hooks)
        val collideB = DynamoInstanceHandle("BB", hooks)
        expect(collideA.dynamoShapeId == collideB.dynamoShapeId).toBe(false)

        // Same class + same property insertion sequence share the same shapeId;
        // different insertion order yields a distinct shapeId
        val h1 = DynamoInstanceHandle("ShapeBox", hooks)
        val h2 = DynamoInstanceHandle("ShapeBox", hooks)
        val h3 = DynamoInstanceHandle("ShapeBox", hooks)
        expect(h1.dynamoShapeId).toBe(h2.dynamoShapeId)

        h1.writeProperty("x", 1)
        h1.writeProperty("y", 2)
        h2.writeProperty("x", 10)
        h2.writeProperty("y", 20)
        expect(h1.dynamoShapeId).toBe(h2.dynamoShapeId)

        h3.writeProperty("y", 2)
        h3.writeProperty("x", 1)
        expect(h3.dynamoShapeId == h1.dynamoShapeId).toBe(false)

        // M10: readProperty miss passes handle (this), never internal slotValues list
        val probe = DynamoInstanceHandle("ProbeBox", hooks)
        probe.readProperty("missing")
        expect(observedTargets.size).toBe(1)
        expect(observedTargets[0] === probe).toBe(true)

        // AutoCloseable controller cleans up and rejects subsequent calls
        val fn = DynamoIrBuilder("ping", "ping", returnType = DynamoType.I32).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I32)
            constI32(r, 7)
            ret(r)
        }.build()
        val mod = DynamoModule("CloseKit", "com.example.close", functions = listOf(fn))
        val ctrl = DynamoClassController(mod, hooks, DynamoExecutionTier.INTERPRETER)
        expect(ctrl.invokeFunction("ping")).toBe(7)
        ctrl.close()
        ctrl.close() // idempotent
        expect(ctrl.isClosed).toBe(true)
        expect { ctrl.invokeFunction("ping") }.toThrow(IllegalStateException::class)
    }

    it("generatorsEmitCompiledBackedKotlinAndJavaForAllModifiersAndConstructs") {
        val iface = DynamoInterfaceDecl(
            name = "WorkerApi",
            packageName = "com.example.gen",
            superInterfaces = listOf("Any"),
            constants = mapOf("MAX" to 9),
            methods = listOf(
                DynamoMethodDecl(
                    "run",
                    function = DynamoIrBuilder("WorkerApi_run", "run", returnType = DynamoType.Void, isAsync = true).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val unitEnum = DynamoEnumDecl(
            name = "Kind",
            packageName = "com.example.gen",
            interfaces = listOf("com.example.gen.WorkerApi"),
            entries = listOf(DynamoEnumEntryDecl("ONE"), DynamoEnumEntryDecl("TWO")),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "create",
                    function = DynamoIrBuilder("Kind_create", "create", listOf(DynamoParamDecl("n", DynamoType.Str)), DynamoType.Str).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.Str)
                        loadParam(r0, 0)
                        ret(r0)
                    }.build()
                )
            )
        )

        val fpEnum = DynamoEnumDecl(
            name = "Scale",
            packageName = "com.example.gen",
            backingType = DynamoType.F64,
            entries = listOf(DynamoEnumEntryDecl("HALF", 0.5))
        )

        val emptyEnum = DynamoEnumDecl(name = "BlankEnum", packageName = "com.example.gen")

        val abstractCls = DynamoClassDecl(
            name = "AbstractThing",
            packageName = "com.example.gen",
            modifiers = setOf(DynamoModifier.ABSTRACT),
            typeParameters = listOf("T"),
            methods = listOf(
                DynamoMethodDecl(
                    "step",
                    visibility = DynamoVisibility.PROTECTED,
                    modifiers = setOf(DynamoModifier.ABSTRACT),
                    function = DynamoIrBuilder("abs_step", "step", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val sealedCls = DynamoClassDecl(
            name = "SealedThing",
            packageName = "com.example.gen",
            modifiers = setOf(DynamoModifier.SEALED)
        )

        val finalCls = DynamoClassDecl(
            name = "FinalThing",
            packageName = "com.example.gen",
            superClass = "com.example.gen.AbstractThing<String>",
            interfaces = listOf("com.example.gen.WorkerApi"),
            modifiers = setOf(DynamoModifier.FINAL),
            constants = mapOf("FLAG" to true, "NUM" to 4L, "DBL" to 2.5, "TXT" to "ok", "NIL" to null),
            fields = listOf(
                DynamoFieldDecl("ro", DynamoType.I32, DynamoVisibility.INTERNAL, setOf(DynamoModifier.READONLY)),
                DynamoFieldDecl("rw", DynamoType.Str, DynamoVisibility.PRIVATE)
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "run",
                    modifiers = setOf(DynamoModifier.OVERRIDE, DynamoModifier.FINAL),
                    function = DynamoIrBuilder("FinalThing_run", "run", returnType = DynamoType.Void, isAsync = true).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "helper",
                    function = DynamoIrBuilder("FinalThing_helper", "helper", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val initFn = DynamoIrBuilder("__init", "__init", returnType = DynamoType.Void).apply {
            createBlock("entry")
            retVoid()
        }.build()

        val topFn = DynamoIrBuilder("ping", "ping", returnType = DynamoType.I32).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I32)
            constI32(r0, 1)
            ret(r0)
        }.build()

        val module = DynamoModule(
            name = "AllGen",
            packageName = "com.example.gen",
            interfaces = listOf(iface),
            enums = listOf(unitEnum, fpEnum, emptyEnum),
            classes = listOf(abstractCls, sealedCls, finalCls),
            functions = listOf(topFn),
            topLevelInit = initFn,
            constants = mapOf("VER" to 3)
        )

        val ktMap = KotlinClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/example/gen/WorkerApi.kt" in ktMap).toBe(true)
        expect("com/example/gen/Kind.kt" in ktMap).toBe(true)
        expect("com/example/gen/Scale.kt" in ktMap).toBe(true)
        expect("com/example/gen/BlankEnum.kt" in ktMap).toBe(true)
        expect("com/example/gen/AbstractThing.kt" in ktMap).toBe(true)
        expect("com/example/gen/SealedThing.kt" in ktMap).toBe(true)
        expect("com/example/gen/FinalThing.kt" in ktMap).toBe(true)
        expect("com/example/gen/AllGenModule.kt" in ktMap).toBe(true)
        expect(ktMap.getValue("com/example/gen/SealedThing.kt").contains("sealed class SealedThing")).toBe(true)
        expect(ktMap.getValue("com/example/gen/FinalThing.kt").contains("final override suspend fun run(): Unit")).toBe(true)

        val javaMap = JavaClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/example/gen/WorkerApi.java" in javaMap).toBe(true)
        expect("com/example/gen/Kind.java" in javaMap).toBe(true)
        expect("com/example/gen/Scale.java" in javaMap).toBe(true)
        expect("com/example/gen/BlankEnum.java" in javaMap).toBe(true)
        expect("com/example/gen/AbstractThing.java" in javaMap).toBe(true)
        expect("com/example/gen/FinalThing.java" in javaMap).toBe(true)
        expect("com/example/gen/AllGenModule.java" in javaMap).toBe(true)
        expect(javaMap.getValue("com/example/gen/Scale.java").contains("Double.compare(item.value, value) == 0")).toBe(true)
        expect(javaMap.getValue("com/example/gen/Kind.java").contains("public static String create(")).toBe(true)
        expect("com/example/gen/AllGenRuntime.kt" in ktMap).toBe(true)
        expect("com/example/gen/AllGenRuntime.java" in javaMap).toBe(true)
        expect(ktMap.getValue("com/example/gen/FinalThing.kt").contains("class FinalThing : com.example.gen.AbstractThing<String>, com.example.gen.WorkerApi {")).toBe(true)
        expect(ktMap.getValue("com/example/gen/FinalThing.kt").contains("AbstractThing<String>(controller)")).toBe(false)
        expect(ktMap.getValue("com/example/gen/SealedThing.kt").contains("protected constructor(")).toBe(true)
    }

    it("codecRoundTripsAndWave2WrappersCoverOperatorsNamespacesVisibilityCollisionsAndOverloads") {
        val baseCls = DynamoClassDecl(
            name = "Animal",
            packageName = "com.example.w2",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("Animal_init", "<init>", listOf(DynamoParamDecl("name", DynamoType.Str)), DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.w2.Animal"))
                        val rN = allocReg(DynamoType.Str)
                        loadThis(rThis)
                        loadParam(rN, 0)
                        setField(rThis, "name", rN)
                        retVoid()
                    }.build()
                )
            ),
            fields = listOf(DynamoFieldDecl("name", DynamoType.Str, initialValue = ""))
        )

        val dogCls = DynamoClassDecl(
            name = "Dog",
            packageName = "com.example.w2",
            superClass = "com.example.w2.Animal",
            staticFields = listOf(DynamoFieldDecl("SPECIES_COUNT", DynamoType.I32, initialValue = 2, hasExplicitInitializer = true)),
            constructors = listOf(
                DynamoConstructorDecl(
                    superArgCount = 1,
                    function = DynamoIrBuilder(
                        "Dog_init",
                        "<init>",
                        listOf(
                            DynamoParamDecl("name", DynamoType.Str),
                            DynamoParamDecl("age", DynamoType.I32, defaultValue = 1, hasDefaultValue = true)
                        ),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.w2.Dog"))
                        val rA = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        loadParam(rA, 1)
                        setField(rThis, "age", rA)
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "__get",
                    function = DynamoIrBuilder("__get", "__get", listOf(DynamoParamDecl("idx", DynamoType.I32)), DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        constStr(r, "slot")
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "__set",
                    function = DynamoIrBuilder("__set", "__set", listOf(DynamoParamDecl("idx", DynamoType.I32), DynamoParamDecl("v", DynamoType.Str)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    "__invoke",
                    function = DynamoIrBuilder("__invoke", "__invoke", listOf(DynamoParamDecl("suffix", DynamoType.Str)), DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        loadParam(r, 0)
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "format",
                    function = DynamoIrBuilder("fmt_i32", "format", listOf(DynamoParamDecl("v", DynamoType.I32)), DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        constStr(r, "int")
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "format",
                    function = DynamoIrBuilder("fmt_str", "format", listOf(DynamoParamDecl("v", DynamoType.Str)), DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        constStr(r, "str")
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "secretHelper",
                    visibility = DynamoVisibility.PRIVATE,
                    function = DynamoIrBuilder("secretHelper", "secretHelper", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val roleEnum = DynamoEnumDecl(
            name = "Role",
            packageName = "com.example.w2",
            constants = mapOf("DEFAULT_NAME" to "USER"),
            entries = listOf(DynamoEnumEntryDecl("USER"), DynamoEnumEntryDecl("ADMIN")),
            methods = listOf(
                DynamoMethodDecl(
                    "badge",
                    function = DynamoIrBuilder("Role_badge", "badge", returnType = DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        constStr(r, "[badge]")
                        ret(r)
                    }.build()
                )
            )
        )

        val hiddenFn = DynamoIrBuilder("hiddenFn", "hiddenFn", returnType = DynamoType.I32, isExported = false).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I32)
            constI32(r, 7)
            ret(r)
        }.build()

        val hiddenCls = DynamoClassDecl(
            name = "HiddenInternal",
            packageName = "com.example.w2",
            isExported = false
        )

        val nsDecl = DynamoNamespaceDecl(
            name = "Ns",
            docComment = "Namespace docs",
            namespaces = listOf(DynamoNamespaceDecl("Deep", constants = mapOf("K" to 9))),
            classes = listOf(DynamoClassDecl("Boxed", packageName = "com.example.w2")),
            functions = listOf(
                DynamoIrBuilder("nsPing", "nsPing", returnType = DynamoType.Str).apply {
                    createBlock("entry")
                    val r = allocReg(DynamoType.Str)
                    constStr(r, "pong")
                    ret(r)
                }.build()
            )
        )

        val collisionModuleCls = DynamoClassDecl(name = "CollisionModule", packageName = "com.example.w2")

        val fnWithRegex = DynamoIrBuilder(
            id = "regexUser",
            name = "regexUser",
            params = listOf(DynamoParamDecl("in", DynamoType.GenericRef("kotlin.collections.List", listOf(DynamoType.MapOf(DynamoType.Str, DynamoType.U8))))),
            returnType = DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)),
            sourceSpan = DynamoSourceSpan("src/w2.ts", 10, 2, 12, 4),
            annotations = listOf(DynamoAnnotation("Deprecated")),
            reflection = DynamoReflectionMetadata("regexUser")
        ).apply {
            createBlock("entry")
            val rB = allocReg(DynamoType.Dynamic)
            val rR = allocReg(DynamoType.Dynamic)
            val rF = allocReg(DynamoType.Dynamic)
            val rP = allocReg(DynamoType.Dynamic)
            constBytes(rB, byteArrayOf(1, 2))
            loadPrecompiledRegex(rR, DynamoRegexDescriptor("a+", "g", DynamoRegexDialect.ECMASCRIPT))
            loadFormatTemplate(rF, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%d"))
            loadPrecompiledObject(rP, DynamoPrecompiledArtifactDescriptor("tbl", "v", mapOf("x" to 1)))
            val rS = allocReg(DynamoType.Str)
            constStr(rS, "ok")
            ret(rS)
        }.build()

        val module = DynamoModule(
            name = "Collision",
            packageName = "com.example.w2",
            classes = listOf(baseCls, dogCls, hiddenCls, collisionModuleCls),
            enums = listOf(roleEnum),
            functions = listOf(hiddenFn, fnWithRegex),
            namespaces = listOf(nsDecl),
            exportDecls = listOf(DynamoExportDecl("exposedAlias", "hiddenFn", DynamoExportKind.FUNCTION)),
            reExports = listOf(DynamoReExportDecl("dep-mod", "foo", "foo")),
            byteBlobs = listOf(byteArrayOf(9, 8))
        )

        val encoded = DynamoModuleCodec.encodeToBase64Chunks(module, chunkSize = 128)
        expect(encoded.size >= 2).toBe(true)
        val decoded = DynamoModuleCodec.decodeFromBase64Chunks(*encoded.toTypedArray())
        expect(decoded).toEqual(module)

        val ktOut = KotlinClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/example/w2/CollisionRuntime.kt" in ktOut).toBe(true)
        expect("com/example/w2/CollisionModuleFacade.kt" in ktOut).toBe(true)
        expect("com/example/w2/Ns.kt" in ktOut).toBe(true)
        expect("com/example/w2/HiddenInternal.kt" !in ktOut).toBe(true)

        val dogKt = ktOut.getValue("com/example/w2/Dog.kt")
        expect(dogKt.contains(": super(controller, name)")).toBe(true)
        expect(dogKt.contains("operator fun get(")).toBe(true)
        expect(dogKt.contains("operator fun set(")).toBe(true)
        expect(dogKt.contains("operator fun invoke(")).toBe(true)
        expect(dogKt.contains("SPECIES_COUNT")).toBe(true)
        expect(dogKt.contains("secretHelper")).toBe(false)
        expect(dogKt.contains("CollisionRuntime.defaultController()")).toBe(true)

        val roleKt = ktOut.getValue("com/example/w2/Role.kt")
        expect(roleKt.contains("DEFAULT_NAME")).toBe(true)
        expect(roleKt.contains("fun badge(")).toBe(true)

        val nsKt = ktOut.getValue("com/example/w2/Ns.kt")
        expect(nsKt.contains("object Deep")).toBe(true)
        expect(nsKt.contains("class Boxed")).toBe(true)
        expect(nsKt.contains("fun nsPing()")).toBe(true)

        val modKt = ktOut.getValue("com/example/w2/CollisionModuleFacade.kt")
        expect(modKt.contains("fun exposedAlias()")).toBe(true)
        expect(modKt.contains("fun hiddenFn(")).toBe(false)

        val javaOut = JavaClassWrapperGenerator().generate(module, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/example/w2/CollisionRuntime.java" in javaOut).toBe(true)
        expect("com/example/w2/CollisionModuleFacade.java" in javaOut).toBe(true)
        val dogJava = javaOut.getValue("com/example/w2/Dog.java")
        expect(dogJava.contains("super(controller, name);")).toBe(true)
        expect(dogJava.contains("getSPECIES_COUNT(")).toBe(true)
        expect(dogJava.contains("setSPECIES_COUNT(")).toBe(true)
        expect(dogJava.contains("secretHelper")).toBe(false)
        expect(javaOut.getValue("com/example/w2/Ns.java").contains("public static final class Deep")).toBe(true)
        expect(javaOut.getValue("com/example/w2/Ns.java").contains("public static class Boxed")).toBe(true)

        val ctrl = DynamoClassController(module, DynamoDefaultRuntimeHooks(), DynamoExecutionTier.INTERPRETER)
        val dogHandle = ctrl.createInstanceHandle("Dog")
        expect(ctrl.invokeMethod(dogHandle, "format", arrayOf(42))).toBe("int")
        expect(ctrl.invokeMethod(dogHandle, "format", arrayOf("hello"))).toBe("str")
        expect(ctrl.invokeFunction("nsPing")).toBe("pong")
        expect(ctrl.readStaticField("Dog", "SPECIES_COUNT")).toBe(2)
        ctrl.writeStaticField("Dog", "SPECIES_COUNT", 5)
        expect(ctrl.readStaticField("Dog", "SPECIES_COUNT")).toBe(5)
        val boxHandle = ctrl.createInstanceHandle("Ns.Boxed")
        ctrl.invokeConstructor(boxHandle, "Ns.Boxed")
        val roleHandle = ctrl.createInstanceHandle("Role")
        expect(ctrl.invokeMethod(roleHandle, "badge")).toBe("[badge]")
    }
}
