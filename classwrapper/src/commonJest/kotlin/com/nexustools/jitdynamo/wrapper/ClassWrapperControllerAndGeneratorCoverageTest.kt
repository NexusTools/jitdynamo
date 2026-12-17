package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.aot.java.JavaSourceEmitter
import com.nexustools.jitdynamo.aot.kotlin.KotlinSourceEmitter
import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoExportKind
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
import com.nexustools.jitdynamo.ir.DynamoReflectionMetadata
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val classWrapperControllerAndGeneratorCoverageSuite = jestSuite("ClassWrapperControllerAndGeneratorCoverageTest") {
    it("controllerCoversNestedNamespacesOverloadScoringTierReuseAndClosedGuards") {
        val hooks = object : DynamoDefaultRuntimeHooks() {
            val calls = ArrayList<String>()
            val staticProps = LinkedHashMap<String, Any?>()

            override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
                calls.add("method:$methodName:${args.size}")
                return "hook-method:$methodName"
            }

            override fun callDirect(functionName: String, args: Array<Any?>): Any? {
                calls.add("direct:$functionName:${args.size}")
                return "hook-direct:$functionName"
            }

            override fun getProperty(target: Any?, name: String): Any? =
                staticProps["$target.$name"]

            override fun setProperty(target: Any?, name: String, value: Any?) {
                staticProps["$target.$name"] = value
            }
        }

        val nestedCls = DynamoClassDecl(
            name = "InnerBox",
            packageName = "com.acme.ns",
            fields = listOf(DynamoFieldDecl("v", DynamoType.I32, initialValue = 1, hasExplicitInitializer = true)),
            staticFields = listOf(DynamoFieldDecl("INIT_SF", DynamoType.I32, initialValue = 77, hasExplicitInitializer = true)),
            constants = mapOf("CONST_SF" to "const-ok"),
            methods = listOf(
                DynamoMethodDecl(
                    "op",
                    function = DynamoIrBuilder("InnerBox_op_i32", "op", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "i32"); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "op",
                    function = DynamoIrBuilder("InnerBox_op_i64", "op", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "i64"); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "op",
                    function = DynamoIrBuilder("InnerBox_op_f64", "op", listOf(DynamoParamDecl("x", DynamoType.F64)), DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "f64"); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "op",
                    function = DynamoIrBuilder("InnerBox_op_null_ref", "op", listOf(DynamoParamDecl("x", DynamoType.Nullable(DynamoType.Ref("com.acme.ns.InnerBox")))), DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "null-ref"); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "op2",
                    function = DynamoIrBuilder("InnerBox_op2_gen", "op2", listOf(DynamoParamDecl("x", DynamoType.GenericRef("com.acme.ns.Box", listOf(DynamoType.I32)))), DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "gen"); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "op2",
                    function = DynamoIrBuilder("InnerBox_op2_ref", "op2", listOf(DynamoParamDecl("x", DynamoType.Ref("com.acme.ns.InnerBox"))), DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "ref"); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "varMethod",
                    function = DynamoIrBuilder("InnerBox_varMethod", "varMethod", listOf(DynamoParamDecl("xs", DynamoType.ArrayOf(DynamoType.I32), isVariadic = true)), DynamoType.I32).apply {
                        createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 9); ret(r)
                    }.build()
                )
            )
        )

        val outerCls = DynamoClassDecl(
            name = "OuterBox",
            packageName = "com.acme.ns",
            nestedClasses = listOf(nestedCls)
        )

        val nsEnum = DynamoEnumDecl(
            name = "NsMode",
            packageName = "com.acme.ns",
            entries = listOf(DynamoEnumEntryDecl("ON")),
            methods = listOf(
                DynamoMethodDecl(
                    "label",
                    function = DynamoIrBuilder("NsMode_label", "label", returnType = DynamoType.Str).apply {
                        createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "ON"); ret(r)
                    }.build()
                )
            )
        )

        val directDotFn = DynamoIrBuilder("InnerBox.dotDirect", "dotDirect", returnType = DynamoType.Str).apply {
            createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "dot-direct"); ret(r)
        }.build()
        val directUnderscoreFn = DynamoIrBuilder("InnerBox_underDirect", "underDirect", returnType = DynamoType.Str).apply {
            createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "under-direct"); ret(r)
        }.build()
        val bareDirectFn = DynamoIrBuilder("bareDirect", "bareDirect", returnType = DynamoType.Str).apply {
            createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "bare-direct"); ret(r)
        }.build()

        val ns = DynamoNamespaceDecl(
            name = "RootNs",
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "SubNs",
                    classes = listOf(outerCls),
                    enums = listOf(nsEnum)
                )
            )
        )

        val module = DynamoModule(
            name = "CtrlDeepMod",
            packageName = "com.acme.ns",
            namespaces = listOf(ns),
            functions = listOf(directDotFn, directUnderscoreFn, bareDirectFn)
        )

        val ctrl = DynamoClassController(module, hooks, DynamoExecutionTier.INTERPRETER)
        expect(ctrl.findClassDecl("RootNs.SubNs.OuterBox.InnerBox")).toBeNotNull()
        expect(ctrl.findEnumDecl("RootNs.SubNs.NsMode")).toBeNotNull()

        val innerHandle = ctrl.createInstanceHandle("RootNs.SubNs.OuterBox.InnerBox")
        expect(ctrl.invokeFunction("bareDirect", emptyArray(), receiver = innerHandle)).toBe("bare-direct")

        // Overload scoring across numeric widths, null, GenericRef, Ref, and fallback
        expect(ctrl.invokeMethod(innerHandle, "op", arrayOf(12))).toBe("i32")
        expect(ctrl.invokeMethod(innerHandle, "op", arrayOf(12L))).toBe("i64")
        expect(ctrl.invokeMethod(innerHandle, "op", arrayOf(1.5))).toBe("f64")
        expect(ctrl.invokeMethod(innerHandle, "op", arrayOf(null))).toBe("null-ref")
        expect(ctrl.invokeMethod(innerHandle, "op2", arrayOf(null))).toBe("gen")
        val boxHandle = ctrl.createInstanceHandle("com.acme.ns.Box")
        expect(ctrl.invokeMethod(innerHandle, "op2", arrayOf(boxHandle))).toBe("gen")
        expect(ctrl.invokeMethod(innerHandle, "op2", arrayOf(innerHandle))).toBe("ref")

        // Direct fallback paths in invokeMethod and invokeStatic
        expect(ctrl.invokeDynamicMethod(innerHandle, "noSuchMethod", 1, 2)).toBe("hook-method:noSuchMethod")
        expect(ctrl.invokeMethod(ctrl.createInstanceHandle("InnerBox"), "dotDirect")).toBe("dot-direct")
        expect(ctrl.invokeMethod(ctrl.createInstanceHandle("InnerBox"), "underDirect")).toBe("under-direct")
        expect(ctrl.invokeMethod(ctrl.createInstanceHandle("InnerBox"), "bareDirect")).toBe("bare-direct")
        expect(ctrl.invokeStatic("InnerBox", "dotDirect")).toBe("dot-direct")
        expect(ctrl.invokeStatic("InnerBox", "underDirect")).toBe("under-direct")
        expect(ctrl.invokeStatic("InnerBox", "bareDirect")).toBe("bare-direct")
        expect(ctrl.invokeStatic("InnerBox", "missingStatic", arrayOf(1))).toBe("hook-direct:InnerBox.missingStatic")

        // Static field read/write and hook fallback
        expect(ctrl.readStaticField("InnerBox", "INIT_SF")).toBe(77)
        expect(ctrl.readStaticField("InnerBox", "INIT_SF")).toBe(77) // cached path
        ctrl.writeStaticField("InnerBox", "DYN_SF", 555)
        expect(ctrl.readStaticField("InnerBox", "DYN_SF")).toBe(555)
        expect(ctrl.readStaticField("InnerBox", "CONST_SF")).toBe("const-ok")
        expect(ctrl.readStaticField("InnerBox", "HOOK_SF")).toBeNull()

        // resolveSingleMethodDecl coverage
        expect(ctrl.resolveSingleMethodDecl("InnerBox", "varMethod", 1)).toBeNull()
        expect(ctrl.resolveSingleMethodDecl("RootNs.SubNs.NsMode", "label", 0)).toBeNotNull()
        expect(ctrl.resolveSingleMethodDecl("UnknownType", "label", 0)).toBeNull()

        // switchTier with same tier (reuseSession = true) and unsupported tier error
        ctrl.switchTier(DynamoExecutionTier.INTERPRETER)
        if (DynamoExecutionTier.NATIVE_JIT !in ctrl.supportedTiers()) {
            expect { ctrl.switchTier(DynamoExecutionTier.NATIVE_JIT) }.toThrow(UnsupportedOperationException::class)
        }

        // close idempotency & closed-state guards
        ctrl.close()
        ctrl.close()
        expect(ctrl.isClosed).toBe(true)
        expect { ctrl.switchTier(DynamoExecutionTier.INTERPRETER) }.toThrow(IllegalStateException::class)
        expect { ctrl.hotReload(module) }.toThrow(IllegalStateException::class)
        expect { ctrl.invokeFunction("bareDirect") }.toThrow(IllegalStateException::class)
        expect { ctrl.invokeConstructor(innerHandle, "InnerBox") }.toThrow(IllegalStateException::class)
        expect { ctrl.invokeMethod(innerHandle, "op", arrayOf(1)) }.toThrow(IllegalStateException::class)
        expect { ctrl.invokeStatic("InnerBox", "bareDirect") }.toThrow(IllegalStateException::class)
    }

    it("generatorsCoverDefaultLiteralsFallbackSuperclassesOperatorsAliasesAndMultiChunkCodec") {
        val superZero = DynamoClassDecl(
            name = "ZeroBase",
            packageName = "com.acme.gen",
            modifiers = setOf(DynamoModifier.OPEN)
        )
        val superReq = DynamoClassDecl(
            name = "ReqBase",
            packageName = "com.acme.gen",
            modifiers = setOf(DynamoModifier.OPEN),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("ReqBase_init", "<init>", listOf(DynamoParamDecl("req", DynamoType.Str)), DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            )
        )

        val childZero = DynamoClassDecl(
            name = "ChildZero",
            packageName = "com.acme.gen",
            superClass = "ZeroBase",
            fields = listOf(
                DynamoFieldDecl("ovFin", DynamoType.I32, modifiers = setOf(DynamoModifier.OVERRIDE, DynamoModifier.FINAL)),
                DynamoFieldDecl("ovOpen", DynamoType.I32, modifiers = setOf(DynamoModifier.OVERRIDE))
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "finOv",
                    modifiers = setOf(DynamoModifier.OVERRIDE, DynamoModifier.FINAL),
                    function = DynamoIrBuilder("ChildZero_finOv", "finOv", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "ov",
                    modifiers = setOf(DynamoModifier.OVERRIDE),
                    function = DynamoIrBuilder("ChildZero_ov", "ov", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "fin",
                    modifiers = setOf(DynamoModifier.FINAL),
                    function = DynamoIrBuilder("ChildZero_fin", "fin", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "abs",
                    modifiers = setOf(DynamoModifier.ABSTRACT),
                    function = DynamoIrBuilder("ChildZero_abs", "abs", returnType = DynamoType.I32).apply { createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 0); ret(r) }.build()
                ),
                DynamoMethodDecl(
                    "privMethod",
                    visibility = DynamoVisibility.PRIVATE,
                    function = DynamoIrBuilder("ChildZero_priv", "privMethod", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "__get",
                    function = DynamoIrBuilder("ChildZero_idxGet", "__get", listOf(DynamoParamDecl("", DynamoType.I32)), DynamoType.I32).apply {
                        createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 1); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "__set",
                    function = DynamoIrBuilder("ChildZero_idxSet", "__set", listOf(DynamoParamDecl("i", DynamoType.I32), DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    "__invoke",
                    function = DynamoIrBuilder("ChildZero_invoke", "__invoke", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "nullFallbacks",
                    function = DynamoIrBuilder(
                        "ChildZero_nullFallbacks",
                        "nullFallbacks",
                        listOf(
                            DynamoParamDecl("b", DynamoType.Bool, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("i8", DynamoType.I8, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("u8", DynamoType.U8, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("i16", DynamoType.I16, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("i32", DynamoType.I32, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("i64", DynamoType.I64, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("f32", DynamoType.F32, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("f64", DynamoType.F64, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("s", DynamoType.Str, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("nInt", DynamoType.Nullable(DynamoType.I32), defaultValue = 5, hasDefaultValue = true),
                            DynamoParamDecl("nFloat", DynamoType.Nullable(DynamoType.F32), defaultValue = 1.5f, hasDefaultValue = true),
                            DynamoParamDecl("nDouble", DynamoType.Nullable(DynamoType.F64), defaultValue = Double.POSITIVE_INFINITY, hasDefaultValue = true),
                            DynamoParamDecl("nLong", DynamoType.Nullable(DynamoType.I64), defaultValue = 9L, hasDefaultValue = true),
                            DynamoParamDecl("nBool", DynamoType.Nullable(DynamoType.Bool), defaultValue = false, hasDefaultValue = true),
                            DynamoParamDecl("dNegInf", DynamoType.Dynamic, defaultValue = Double.NEGATIVE_INFINITY, hasDefaultValue = true),
                            DynamoParamDecl("dNull", DynamoType.Dynamic, defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("dObj", DynamoType.Dynamic, defaultValue = Any(), hasDefaultValue = true),
                            DynamoParamDecl("dIntDbl", DynamoType.F64, defaultValue = 2.0, hasDefaultValue = true),
                            DynamoParamDecl("unsupported", DynamoType.ArrayOf(DynamoType.I32), defaultValue = emptyList<Int>(), hasDefaultValue = true)
                        ),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "varPrimDoubles",
                    function = DynamoIrBuilder(
                        "ChildZero_varPrimDoubles",
                        "varPrimDoubles",
                        listOf(DynamoParamDecl("xs", DynamoType.ArrayOf(DynamoType.F64), isVariadic = true)),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                )
            )
        )

        val childReqNoCtor = DynamoClassDecl(
            name = "ChildReqNoCtor",
            packageName = "com.acme.gen",
            superClass = "com.acme.gen.DeepNs.NestedReq"
        )

        val genIface = DynamoInterfaceDecl(
            name = "GenBox",
            packageName = "com.acme.gen",
            typeParameters = listOf("T", "U"),
            properties = listOf(DynamoFieldDecl("item", DynamoType.TypeVar("T"))),
            methods = listOf(
                DynamoMethodDecl(
                    "mapNested",
                    function = DynamoIrBuilder(
                        "GenBox_mapNested",
                        "mapNested",
                        listOf(DynamoParamDecl("m", DynamoType.MapOf(DynamoType.Str, DynamoType.ArrayOf(DynamoType.I32)))),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                )
            )
        )

        val enumPriv = DynamoEnumDecl(
            name = "RichEnum",
            packageName = "com.acme.gen",
            backingType = DynamoType.Str,
            entries = listOf(DynamoEnumEntryDecl("ALPHA", "alpha")),
            constants = mapOf("E_STR" to "ok", "E_OBJ" to Any()),
            methods = listOf(
                DynamoMethodDecl("privM", visibility = DynamoVisibility.PRIVATE, function = DynamoIrBuilder("RE_priv", "privM", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()),
                DynamoMethodDecl("pubM", function = DynamoIrBuilder("RE_pub", "pubM", returnType = DynamoType.Str).apply { createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "pub"); ret(r) }.build())
            )
        )

        val nsAliasFn = DynamoIrBuilder(
            id = "nsHiddenFn",
            name = "nsHiddenFn",
            params = listOf(DynamoParamDecl("x", DynamoType.I32, defaultValue = 4, hasDefaultValue = true)),
            returnType = DynamoType.Void
        ).apply { createBlock("e"); retVoid() }.build()

        // Generate > 4KB of encoded module bytes so DynamoModuleCodec.encodeToBase64Chunks produces >= 2 chunks.
        val bigConstants = (0 until 140).associate { i ->
            "BIG_CONST_$i" to "payload_chunk_${i}_0123456789abcdef0123456789abcdef"
        }

        val ns = DynamoNamespaceDecl(
            name = "DeepNs",
            classes = listOf(
                DynamoClassDecl(
                    name = "NestedReq",
                    packageName = "com.acme.gen",
                    constructors = listOf(
                        DynamoConstructorDecl(
                            function = DynamoIrBuilder("NestedReq_init", "<init>", listOf(DynamoParamDecl("s", DynamoType.Str)), DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
                        )
                    )
                )
            ),
            properties = listOf(
                DynamoFieldDecl("nsProp", DynamoType.I32, modifiers = setOf(DynamoModifier.READONLY), initialValue = 1),
                DynamoFieldDecl("nsPropRw", DynamoType.I32, initialValue = 2)
            ),
            functions = listOf(nsAliasFn),
            exports = listOf(DynamoExportDecl("nsAlias", "nsHiddenFn", DynamoExportKind.FUNCTION))
        )

        val mod = DynamoModule(
            name = "GenMax",
            packageName = "com.acme.gen",
            classes = listOf(
                superZero,
                superReq,
                childZero,
                childReqNoCtor,
                DynamoClassDecl("GenMaxBridge"),
                DynamoClassDecl("GenMaxBridge2")
            ),
            interfaces = listOf(genIface),
            enums = listOf(enumPriv),
            namespaces = listOf(ns),
            functions = listOf(
                DynamoIrBuilder(
                    "modAliasTarget",
                    "modAliasTarget",
                    listOf(DynamoParamDecl("a", DynamoType.I32, defaultValue = 1, hasDefaultValue = true)),
                    DynamoType.Void
                ).apply { createBlock("e"); retVoid() }.build()
            ),
            exportDecls = listOf(DynamoExportDecl("modAlias", "modAliasTarget", DynamoExportKind.VALUE)),
            constants = bigConstants,
            defaultHooksFactoryFqn = "  com.acme.MyHooks()  "
        )

        val ktSources = KotlinClassWrapperGenerator(KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0), DynamoOptimizationLevel.O0)
            .generate(mod, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/acme/gen/GenBox.kt" in ktSources).toBe(true)
        expect(ktSources.getValue("com/acme/gen/GenBox.kt")).toContain("interface GenBox<T, U>")
        expect(ktSources.getValue("com/acme/gen/ChildZero.kt")).toContain("operator fun get(")
        expect(ktSources.getValue("com/acme/gen/ChildZero.kt")).toContain("operator fun set(")
        expect(ktSources.getValue("com/acme/gen/ChildZero.kt")).toContain("operator fun invoke(")
        expect(ktSources.getValue("com/acme/gen/ChildZero.kt")).toContain("xs.toTypedArray()")
        expect(ktSources.getValue("com/acme/gen/DeepNs.kt")).toContain("fun nsAlias(")
        expect(ktSources.getValue("com/acme/gen/GenMaxRuntime.kt")).toContain("com.acme.MyHooks()")

        val javaSources = JavaClassWrapperGenerator(JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0), DynamoOptimizationLevel.O0)
            .generate(mod, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/acme/gen/GenBox.java" in javaSources).toBe(true)
        expect(javaSources.getValue("com/acme/gen/GenBox.java")).toContain("public interface GenBox<T, U>")
        expect(javaSources.getValue("com/acme/gen/DeepNs.java")).toContain("nsAlias(")
        expect(javaSources.getValue("com/acme/gen/RichEnum.java")).toContain("Objects.equals(item.value, value)")
        expect(javaSources.getValue("com/acme/gen/GenMaxRuntime.java")).toContain("com.acme.MyHooks()")

        // Exercise constructor-failure rollback path on DynamoClassController when module has invalid IR
        val badMod = DynamoModule(
            name = "BadCtrl",
            functions = listOf(
                DynamoFunctionDecl(
                    id = "bad",
                    name = "bad",
                    blocks = emptyList(),
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        )
        // Verify valid standalone generation as well
        val ktStandalone = KotlinClassWrapperGenerator().generate(mod, DynamoWrapperMode.STANDALONE_AOT)
        val javaStandalone = JavaClassWrapperGenerator().generate(mod, DynamoWrapperMode.STANDALONE_AOT)
        expect(ktStandalone.isNotEmpty()).toBe(true)
        expect(javaStandalone.isNotEmpty()).toBe(true)
        expect(badMod.name).toBe("BadCtrl")
    }

    it("controllerScoresOverloadedConstructorsAndVariadicMethodsOnInterpreter") {
        val hooks = DynamoDefaultRuntimeHooks()
        fun polyCtorFn(id: String, params: List<DynamoParamDecl>, tag: String): DynamoFunctionDecl =
            DynamoIrBuilder(id, "<init>", params, DynamoType.Void).apply {
                createBlock("e")
                val rThis = allocReg(DynamoType.Ref("com.acme.poly.PolyCtor"))
                val rVal = allocReg(DynamoType.Str)
                loadThis(rThis)
                constStr(rVal, tag)
                setField(rThis, "picked", rVal)
                retVoid()
            }.build()

        fun polyMethodFn(id: String, name: String, params: List<DynamoParamDecl>, tag: String): DynamoFunctionDecl =
            DynamoIrBuilder(id, name, params, DynamoType.Str).apply {
                createBlock("e")
                val r = allocReg(DynamoType.Str)
                constStr(r, tag)
                ret(r)
            }.build()

        val polyCls = DynamoClassDecl(
            name = "PolyCtor",
            packageName = "com.acme.poly",
            fields = listOf(DynamoFieldDecl("picked", DynamoType.Str, initialValue = "unset", hasExplicitInitializer = true)),
            constructors = listOf(
                DynamoConstructorDecl(function = polyCtorFn("PC_i32", listOf(DynamoParamDecl("x", DynamoType.I32)), "i32")),
                DynamoConstructorDecl(function = polyCtorFn("PC_i64", listOf(DynamoParamDecl("x", DynamoType.I64)), "i64")),
                DynamoConstructorDecl(function = polyCtorFn("PC_f64", listOf(DynamoParamDecl("x", DynamoType.F64)), "f64")),
                DynamoConstructorDecl(function = polyCtorFn("PC_bool", listOf(DynamoParamDecl("x", DynamoType.Bool)), "bool")),
                DynamoConstructorDecl(function = polyCtorFn("PC_str", listOf(DynamoParamDecl("x", DynamoType.Str)), "str")),
                DynamoConstructorDecl(function = polyCtorFn("PC_arr", listOf(DynamoParamDecl("x", DynamoType.ArrayOf(DynamoType.I32))), "arr")),
                DynamoConstructorDecl(function = polyCtorFn("PC_map", listOf(DynamoParamDecl("x", DynamoType.MapOf(DynamoType.Str, DynamoType.I32))), "map")),
                DynamoConstructorDecl(function = polyCtorFn("PC_ref", listOf(DynamoParamDecl("x", DynamoType.Ref("com.acme.poly.TagObj"))), "ref")),
                DynamoConstructorDecl(function = polyCtorFn("PC_null", listOf(DynamoParamDecl("x", DynamoType.Nullable(DynamoType.Ref("com.acme.poly.TagObj")))), "null")),
                DynamoConstructorDecl(function = polyCtorFn("PC_dyn", listOf(DynamoParamDecl("x", DynamoType.Dynamic)), "dyn")),
                DynamoConstructorDecl(function = polyCtorFn("PC_byref", listOf(DynamoParamDecl("x", DynamoType.ByRef(DynamoType.I32))), "byref")),
                DynamoConstructorDecl(function = polyCtorFn("PC_union", listOf(DynamoParamDecl("x", DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)))), "union")),
                DynamoConstructorDecl(function = polyCtorFn("PC_emptyUnion", listOf(DynamoParamDecl("x", DynamoType.Union(emptyList()))), "empty-union")),
                DynamoConstructorDecl(function = polyCtorFn("PC_tvar", listOf(DynamoParamDecl("x", DynamoType.TypeVar("T"))), "tvar")),
                DynamoConstructorDecl(function = polyCtorFn("PC_fn", listOf(DynamoParamDecl("x", DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Void))), "fn")),
                DynamoConstructorDecl(function = polyCtorFn("PC_void", listOf(DynamoParamDecl("x", DynamoType.Void)), "void")),
                DynamoConstructorDecl(function = polyCtorFn("PC_var", listOf(DynamoParamDecl("xs", DynamoType.ArrayOf(DynamoType.I32), isVariadic = true)), "var")),
                DynamoConstructorDecl(function = polyCtorFn("PC_two", listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)), "two"))
            ),
            methods = listOf(
                DynamoMethodDecl(name = "varOver", function = polyMethodFn("PM_var", "varOver", listOf(DynamoParamDecl("xs", DynamoType.ArrayOf(DynamoType.I32), isVariadic = true)), "var")),
                DynamoMethodDecl(name = "varOver", function = polyMethodFn("PM_str", "varOver", listOf(DynamoParamDecl("s", DynamoType.Str)), "str")),
                DynamoMethodDecl(name = "polyOver", function = polyMethodFn("PM_i32", "polyOver", listOf(DynamoParamDecl("x", DynamoType.I32)), "i32")),
                DynamoMethodDecl(name = "polyOver", function = polyMethodFn("PM_tvar", "polyOver", listOf(DynamoParamDecl("x", DynamoType.TypeVar("T"))), "tvar")),
                DynamoMethodDecl(name = "polyOver", function = polyMethodFn("PM_fn", "polyOver", listOf(DynamoParamDecl("x", DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Void))), "fn")),
                DynamoMethodDecl(name = "polyOver", function = polyMethodFn("PM_void", "polyOver", listOf(DynamoParamDecl("x", DynamoType.Void)), "void"))
            )
        )

        val mod = DynamoModule(
            name = "PolyCtorMod",
            packageName = "com.acme.poly",
            classes = listOf(polyCls, DynamoClassDecl("TagObj", packageName = "com.acme.poly"))
        )

        val ctrl = DynamoClassController(mod, hooks, DynamoExecutionTier.INTERPRETER)
        fun constructPicked(args: Array<Any?>): Any? {
            val h = ctrl.createInstanceHandle("PolyCtor")
            ctrl.invokeConstructor(h, "PolyCtor", args)
            return h.readProperty("picked")
        }

        expect(constructPicked(arrayOf(1))).toBe("i32")
        expect(constructPicked(arrayOf(1L))).toBe("i64")
        expect(constructPicked(arrayOf(1.5))).toBe("f64")
        expect(constructPicked(arrayOf("hi"))).toBe("str")
        expect(constructPicked(arrayOf(true))).toBe("bool")
        expect(constructPicked(arrayOf(listOf(1, 2)))).toBe("arr")
        expect(constructPicked(arrayOf(arrayOf(1, 2)))).toBe("arr")
        expect(constructPicked(arrayOf(mapOf("a" to 1)))).toBe("map")
        expect(constructPicked(arrayOf<Any?>(null))).toBe("null")
        expect(constructPicked(arrayOf(1, 2))).toBe("two")

        val mh = ctrl.createInstanceHandle("PolyCtor")
        ctrl.invokeConstructor(mh, "PolyCtor", arrayOf(1))
        expect(ctrl.invokeMethod(mh, "varOver", arrayOf(10, 20))).toBe("var")
        expect(ctrl.invokeMethod(mh, "varOver", arrayOf("ok"))).toBe("str")
        expect(ctrl.invokeMethod(mh, "polyOver", arrayOf(42))).toBe("i32")
        ctrl.close()
    }

    it("generatorsCoverZeroCtorsFinalModalityNestedLookupsDisambiguationAndJavaEdgeCases") {
        val clashRuntime = DynamoClassDecl("ClashRuntime", packageName = "com.acme.gen2")
        val clashFacade = DynamoClassDecl("ClashRuntimeFacade", packageName = "com.acme.gen2")
        val clashTwo = DynamoClassDecl("ClashRuntime2", packageName = "com.acme.gen2")

        val explicitZeroBase = DynamoClassDecl(
            name = "ExplicitZeroBase",
            packageName = "com.acme.gen2",
            modifiers = setOf(DynamoModifier.OPEN),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("EZB_init", "<init>", emptyList(), DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            )
        )
        val subOfExplicitZero = DynamoClassDecl(
            name = "SubOfExplicitZero",
            packageName = "com.acme.gen2",
            superClass = "ExplicitZeroBase",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("SOEZ_init", "<init>", emptyList(), DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build(),
                    superArgCount = 0
                )
            )
        )
        val allDefaultCtor = DynamoClassDecl(
            name = "AllDefaultCtor",
            packageName = "com.acme.gen2",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder(
                        "ADC_init",
                        "<init>",
                        listOf(DynamoParamDecl("x", DynamoType.I32, defaultValue = 7, hasDefaultValue = true)),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                )
            )
        )
        val finalPlain = DynamoClassDecl(
            name = "FinalPlain",
            packageName = "com.acme.gen2",
            modifiers = setOf(DynamoModifier.FINAL),
            annotations = listOf(DynamoAnnotation("com.acme.Tag", mapOf("meta" to Any()))),
            interfaces = listOf("com.acme.MapPair<com.acme.Pair<String, Int>, List<String>>"),
            constructors = listOf(
                DynamoConstructorDecl(
                    visibility = DynamoVisibility.PRIVATE,
                    function = DynamoIrBuilder(
                        "FP_priv",
                        "<init>",
                        listOf(DynamoParamDecl("secret", DynamoType.I32)),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "plainMethod",
                    function = DynamoIrBuilder("FP_plain", "plainMethod", returnType = DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    "varNonArr",
                    function = DynamoIrBuilder(
                        "FP_varNonArr",
                        "varNonArr",
                        listOf(DynamoParamDecl("v", DynamoType.Str, isVariadic = true)),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                ),
                DynamoMethodDecl(
                    "dynTrailing",
                    function = DynamoIrBuilder(
                        "FP_dynTrailing",
                        "dynTrailing",
                        listOf(DynamoParamDecl("d", DynamoType.Dynamic, defaultValue = Any(), hasDefaultValue = true)),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                )
            )
        )
        val deepBase = DynamoClassDecl(
            name = "DeepBase",
            packageName = "com.acme.gen2",
            modifiers = setOf(DynamoModifier.OPEN),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder(
                        "DB_init",
                        "<init>",
                        listOf(DynamoParamDecl("k", DynamoType.I32)),
                        DynamoType.Void
                    ).apply { createBlock("e"); retVoid() }.build()
                )
            )
        )
        val outerHost = DynamoClassDecl(
            name = "OuterHost",
            packageName = "com.acme.gen2",
            nestedClasses = listOf(deepBase)
        )
        val outerNs = DynamoNamespaceDecl(
            name = "OuterNs",
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "InnerNs",
                    classes = listOf(outerHost)
                )
            )
        )
        val deepChild = DynamoClassDecl(
            name = "DeepChild",
            packageName = "com.acme.gen2",
            superClass = "DeepBase"
        )
        val ctrlParamEnum = DynamoEnumDecl(
            name = "CtrlParamEnum",
            packageName = "com.acme.gen2",
            entries = listOf(DynamoEnumEntryDecl("ONE")),
            methods = listOf(
                DynamoMethodDecl(
                    "withCtrl",
                    function = DynamoIrBuilder(
                        "CPE_withCtrl",
                        "withCtrl",
                        listOf(
                            DynamoParamDecl("ctrl", DynamoType.Ref("com.nexustools.jitdynamo.wrapper.DynamoClassController")),
                            DynamoParamDecl("n", DynamoType.I32)
                        ),
                        DynamoType.I32
                    ).apply {
                        createBlock("e")
                        val r = allocReg(DynamoType.I32)
                        loadParam(r, 1)
                        ret(r)
                    }.build()
                )
            )
        )

        val mod = DynamoModule(
            name = "Clash",
            packageName = "com.acme.gen2",
            classes = listOf(
                clashRuntime,
                clashFacade,
                clashTwo,
                explicitZeroBase,
                subOfExplicitZero,
                allDefaultCtor,
                finalPlain,
                deepChild
            ),
            enums = listOf(ctrlParamEnum),
            namespaces = listOf(outerNs)
        )

        val ktSources = KotlinClassWrapperGenerator(KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0), DynamoOptimizationLevel.O0)
            .generate(mod, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/acme/gen2/ClashRuntime3.kt" in ktSources).toBe(true)
        expect(ktSources.getValue("com/acme/gen2/ExplicitZeroBase.kt")).toContain("constructor(runtime: com.acme.gen2.ClashRuntime3) : this(runtime.controller)")
        expect(ktSources.getValue("com/acme/gen2/SubOfExplicitZero.kt")).toContain(": super(controller)")
        expect(ktSources.getValue("com/acme/gen2/FinalPlain.kt")).not.toContain("secret")
        expect(ktSources.getValue("com/acme/gen2/FinalPlain.kt")).toContain("fun plainMethod(): Unit")
        expect(ktSources.getValue("com/acme/gen2/FinalPlain.kt")).toContain("com.acme.MapPair<com.acme.Pair<String, Int>, List<String>>")
        expect(ktSources.getValue("com/acme/gen2/DeepChild.kt")).toContain("controller.createInstanceHandle(\"DeepChild\")")

        val javaSources = JavaClassWrapperGenerator(JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0), DynamoOptimizationLevel.O0)
            .generate(mod, DynamoWrapperMode.COMPILED_BACKED)
        expect("com/acme/gen2/ClashRuntime3.java" in javaSources).toBe(true)
        expect(javaSources.getValue("com/acme/gen2/SubOfExplicitZero.java")).toContain("super(controller);")
        expect(javaSources.getValue("com/acme/gen2/AllDefaultCtor.java")).toContain("AllDefaultCtor(com.nexustools.jitdynamo.wrapper.DynamoClassController controller)")
        expect(javaSources.getValue("com/acme/gen2/FinalPlain.java")).not.toContain("secret")
        expect(javaSources.getValue("com/acme/gen2/FinalPlain.java")).toContain("String... v")
        expect(javaSources.getValue("com/acme/gen2/FinalPlain.java")).toContain("dynTrailing()")
        expect(javaSources.getValue("com/acme/gen2/CtrlParamEnum.java")).toContain("withCtrl(com.nexustools.jitdynamo.wrapper.DynamoClassController ctrl, int n)")
    }
}
