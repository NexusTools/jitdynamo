package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.aot.java.JavaSourceEmitter
import com.nexustools.jitdynamo.aot.kotlin.KotlinSourceEmitter
import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoExportKind
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoInstruction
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
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val classWrapperWave2CoverageSuite = jestSuite("ClassWrapperWave2CoverageTest") {
    it("moduleCodecRoundTripsAllIrNodesTypesValuesAndRejectsMalformedInputs") {
        val allTypes = listOf(
            DynamoType.Void,
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32,
            DynamoType.I64,
            DynamoType.F32,
            DynamoType.F64,
            DynamoType.Str,
            DynamoType.Dynamic,
            DynamoType.Ref("com.acme.Item"),
            DynamoType.GenericRef("com.acme.Box", listOf(DynamoType.Str, DynamoType.I32)),
            DynamoType.Union(listOf(DynamoType.Str, DynamoType.I64)),
            DynamoType.ArrayOf(DynamoType.F32),
            DynamoType.MapOf(DynamoType.Str, DynamoType.U8),
            DynamoType.Tuple(listOf(DynamoType.Bool, DynamoType.I16)),
            DynamoType.Nullable(DynamoType.I8),
            DynamoType.ByRef(DynamoType.F64),
            DynamoType.TypeVar("T", listOf(DynamoType.Ref("com.acme.Base"))),
            DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str, isAsync = true)
        )

        val nestedFn = DynamoFunctionDecl(
            id = "nested_0",
            name = "nested_0",
            params = listOf(
                DynamoParamDecl("p", DynamoType.I32, defaultValue = 1, hasDefaultValue = true, annotations = listOf(DynamoAnnotation("Deprecated")))
            ),
            returnType = DynamoType.I32,
            captureNames = listOf("capA"),
            captureIsByRef = booleanArrayOf(true),
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    label = "entry",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.CONST_I32, dst = 0, constIndex = 0, switchKeys = longArrayOf(1L), switchTargets = intArrayOf(0), argRegs = intArrayOf(0), typeArg = DynamoType.I32, predicate = DynamoCmpPredicate.GE, line = 12),
                        DynamoInstruction(DynamoOpcode.RETURN, srcA = 0)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.I32),
            constantPool = DynamoConstantPool(
                ints = longArrayOf(7L),
                doubles = doubleArrayOf(2.5),
                strings = arrayOf("hi"),
                symbols = arrayOf("sym"),
                byteBlobs = arrayOf(byteArrayOf(1, 2, 3)),
                regexDescriptors = arrayOf(DynamoRegexDescriptor("a+", "g", DynamoRegexDialect.PCRE, '#', mapOf("g" to 1))),
                formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.DATE, "Y-m-d", listOf("Y", "m", "d"))),
                precompiledArtifacts = arrayOf(DynamoPrecompiledArtifactDescriptor("ast", "k", mapOf("v" to 1), byteArrayOf(9)))
            ),
            icSlotNames = listOf("slot0"),
            sourceSpan = DynamoSourceSpan("src.ts", 1, 2, 3, 4),
            effects = DynamoFunctionEffects(isPure = true, isLeaf = true, mayMutateGlobals = false),
            reflection = DynamoReflectionMetadata("nested_0", "nested_0", "ns", "ns.nested_0", "doc", "ts", mapOf("k" to "v")),
            frameDescriptor = DynamoStackFrameDescriptor("nested_0", "Owner", "nested_0", "ns", "src.ts", false, "method"),
            annotations = listOf(DynamoAnnotation("MyAnn", mapOf("a" to true))),
            docComment = "Nested doc"
        )

        val outerFn = DynamoFunctionDecl(
            id = "outerFn",
            name = "outerFn",
            params = allTypes.mapIndexed { idx, t -> DynamoParamDecl("p$idx", t, defaultValue = null, hasDefaultValue = false) },
            returnType = DynamoType.Dynamic,
            isAsync = true,
            isGenerator = false,
            blocks = listOf(DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            tryRegions = listOf(DynamoTryRegion(0, 0, 0, finallyBlock = 0, catchReg = 0, catchTypeFqn = "Err")),
            registerCount = allTypes.size,
            registerTypes = allTypes,
            nestedFunctions = listOf(nestedFn)
        )

        val iface = DynamoInterfaceDecl(
            name = "FullIface",
            packageName = "com.acme.codec",
            superInterfaces = listOf("AutoCloseable"),
            typeParameters = listOf("E"),
            properties = listOf(DynamoFieldDecl("prop", DynamoType.Str)),
            methods = listOf(DynamoMethodDecl("ping", function = outerFn)),
            constants = mapOf("C_CHAR" to 'Z'),
            annotations = listOf(DynamoAnnotation("Ann")),
            sourceSpan = DynamoSourceSpan("i.ts", 1),
            reflection = DynamoReflectionMetadata("FullIface"),
            docComment = "Iface doc"
        )

        val en = DynamoEnumDecl(
            name = "FullEnum",
            packageName = "com.acme.codec",
            backingType = DynamoType.I32,
            interfaces = listOf("FullIface"),
            entries = listOf(DynamoEnumEntryDecl("A", 1)),
            methods = listOf(DynamoMethodDecl("m", function = outerFn)),
            staticMethods = listOf(DynamoMethodDecl("sm", function = outerFn)),
            constants = mapOf("EC" to 3L),
            annotations = listOf(DynamoAnnotation("Ann")),
            sourceSpan = DynamoSourceSpan("e.ts", 2),
            reflection = DynamoReflectionMetadata("FullEnum"),
            docComment = "Enum doc"
        )

        val cls = DynamoClassDecl(
            name = "FullClass",
            packageName = "com.acme.codec",
            superClass = "Base",
            interfaces = listOf("FullIface"),
            modifiers = setOf(DynamoModifier.OPEN),
            typeParameters = listOf("T"),
            fields = listOf(DynamoFieldDecl("f", DynamoType.F32, getterFunctionId = "g", setterFunctionId = "s", isOptional = true)),
            staticFields = listOf(DynamoFieldDecl("sf", DynamoType.I8, initialValue = 2.toByte(), hasExplicitInitializer = true)),
            constructors = listOf(DynamoConstructorDecl(superArgCount = 1, function = nestedFn)),
            methods = listOf(DynamoMethodDecl("m", function = outerFn)),
            staticMethods = listOf(DynamoMethodDecl("sm", function = outerFn)),
            constants = mapOf("FLAG" to true, "BYTE" to 1.toByte(), "SHORT" to 2.toShort(), "FLOAT" to 1.25f, "LIST" to listOf(1, "x"), "MAP" to mapOf("k" to 2)),
            annotations = listOf(DynamoAnnotation("Ann", mapOf("v" to 1))),
            sourceSpan = DynamoSourceSpan("c.ts", 5),
            traits = listOf("MyTrait"),
            nestedClasses = listOf(DynamoClassDecl("Nested", packageName = "com.acme.codec")),
            reflection = DynamoReflectionMetadata("FullClass"),
            docComment = "Class doc"
        )

        val ns = DynamoNamespaceDecl(
            name = "NsRoot",
            canonicalName = "com.acme.codec.NsRoot",
            originalName = "NsRoot",
            namespaces = listOf(DynamoNamespaceDecl("Child")),
            classes = listOf(cls),
            interfaces = listOf(iface),
            enums = listOf(en),
            functions = listOf(outerFn),
            constants = mapOf("NC" to 9),
            properties = listOf(DynamoFieldDecl("np", DynamoType.Str)),
            exports = listOf(DynamoExportDecl("ex", "outerFn", DynamoExportKind.FUNCTION, isDefault = true)),
            reExports = listOf(DynamoReExportDecl("./other", isWildcard = true)),
            docComment = "Ns doc",
            sourceSpan = DynamoSourceSpan("ns.ts", 1)
        )

        val module = DynamoModule(
            name = "FullCodec",
            packageName = "com.acme.codec",
            sourceFile = "index.ts",
            classes = listOf(cls),
            interfaces = listOf(iface),
            enums = listOf(en),
            functions = listOf(outerFn),
            topLevelInit = nestedFn,
            constants = mapOf(
                "NIL" to null,
                "B" to true,
                "I8" to 4.toByte(),
                "I16" to 5.toShort(),
                "I32" to 6,
                "I64" to 7L,
                "F32" to 1.5f,
                "F64" to 2.5,
                "CH" to 'Q',
                "S" to "ok",
                "LIST" to listOf("a", 1),
                "MAP" to mapOf("x" to true)
            ),
            exports = listOf("outerFn"),
            metadata = mapOf("version" to "2"),
            namespaces = listOf(ns),
            exportDecls = listOf(DynamoExportDecl("outerFn", "outerFn", DynamoExportKind.FUNCTION)),
            reExports = listOf(DynamoReExportDecl("dep", "a", "b")),
            sourceLanguage = "typescript",
            moduleFormat = "esm",
            reflectionMetadata = DynamoReflectionMetadata("FullCodec"),
            defaultHooksFactoryFqn = "com.acme.CustomHooks",
            compiledRegexPool = listOf(DynamoRegexDescriptor("x", "")),
            formatTemplatePool = listOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")),
            byteBlobs = listOf(byteArrayOf(7, 8)),
            precompiledArtifactPool = listOf(DynamoPrecompiledArtifactDescriptor("tbl", "main"))
        )

        val b64 = DynamoModuleCodec.encodeToBase64(module)
        expect(DynamoModuleCodec.decodeFromBase64(b64)).toEqual(module)
        expect(DynamoModuleCodec.decodeFromBase64("  $b64 \n ")).toEqual(module)

        val bytesMod = DynamoModule("BytesInMap", constants = mapOf("BYTES" to byteArrayOf(3, 4)))
        val decodedBytesMod = DynamoModuleCodec.decodeFromBase64(DynamoModuleCodec.encodeToBase64(bytesMod))
        expect(decodedBytesMod.constants["BYTES"] as ByteArray).toEqual(byteArrayOf(3, 4))

        val singlePadded = DynamoModuleCodec.encodeToBase64(DynamoModule("A"))
        val decodedTiny = DynamoModuleCodec.decodeFromBase64(singlePadded)
        expect(decodedTiny.name).toBe("A")

        val emptyMod = DynamoModule("")
        expect(DynamoModuleCodec.decodeFromBase64(DynamoModuleCodec.encodeToBase64(emptyMod))).toEqual(emptyMod)

        expect { DynamoModuleCodec.encodeToBase64Chunks(module, 0) }.toThrow(IllegalArgumentException::class)
        expect { DynamoModuleCodec.decodeFromBase64("abc") }.toThrow(IllegalArgumentException::class)
        expect { DynamoModuleCodec.decodeFromBase64("ab!d") }.toThrow(IllegalArgumentException::class)
        expect { DynamoModuleCodec.decodeFromBytes(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 2)) }.toThrow(IllegalArgumentException::class)
        expect { DynamoModuleCodec.decodeFromBytes(byteArrayOf(0x44, 0x59, 0x4E, 0x43, 0, 0, 0, 99)) }.toThrow(IllegalArgumentException::class)
        expect { DynamoModuleCodec.decodeFromBytes(byteArrayOf(1, 2)) }.toThrow(IllegalArgumentException::class)
    }

    it("generatorsCoverO0StandaloneDefaultParamsVarargsNamespacesPropertiesEnumsAndCollisions") {
        val baseNoZeroCtor = DynamoClassDecl(
            name = "StrictBase",
            packageName = "",
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("SB_init", "<init>", listOf(DynamoParamDecl("req", DynamoType.Str)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val childDefault = DynamoClassDecl(
            name = "Child",
            packageName = "",
            superClass = "StrictBase",
            annotations = listOf(DynamoAnnotation("SuppressWarnings", mapOf("value" to "all")), DynamoAnnotation("com.acme.Tag", mapOf("k" to "v", "n" to 1, "l" to 2L, "f" to 1.5f, "d" to 2.5, "b" to true))),
            docComment = "Multi-line\nDoc */ end",
            staticFields = listOf(
                DynamoFieldDecl("RO_STAT", DynamoType.I32, modifiers = setOf(DynamoModifier.READONLY), initialValue = 1),
                DynamoFieldDecl("RW_STAT", DynamoType.I8, initialValue = 2.toByte(), hasExplicitInitializer = true)
            ),
            fields = listOf(
                DynamoFieldDecl("hookProp", DynamoType.Str, getterFunctionId = "gFn", setterFunctionId = "sFn"),
                DynamoFieldDecl("roField", DynamoType.U8, modifiers = setOf(DynamoModifier.READONLY)),
                DynamoFieldDecl("privField", DynamoType.I32, visibility = DynamoVisibility.PRIVATE)
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "zeroGet",
                    function = DynamoIrBuilder("zeroGet", "get", returnType = DynamoType.I32).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I32)
                        constI32(r, 1)
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "set",
                    function = DynamoIrBuilder("opSet", "set", listOf(DynamoParamDecl("i", DynamoType.I32), DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    "varInts",
                    function = DynamoIrBuilder("varInts", "varInts", listOf(DynamoParamDecl("xs", DynamoType.ArrayOf(DynamoType.I32), isVariadic = true)), DynamoType.I32).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I32)
                        constI32(r, 0)
                        ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "allDefaults",
                    function = DynamoIrBuilder(
                        "allDefaults",
                        "allDefaults",
                        listOf(
                            DynamoParamDecl("b", DynamoType.Bool, defaultValue = true, hasDefaultValue = true),
                            DynamoParamDecl("i8", DynamoType.I8, defaultValue = 1.toByte(), hasDefaultValue = true),
                            DynamoParamDecl("u8", DynamoType.U8, defaultValue = 2, hasDefaultValue = true),
                            DynamoParamDecl("i16", DynamoType.I16, defaultValue = 3.toShort(), hasDefaultValue = true),
                            DynamoParamDecl("i64", DynamoType.I64, defaultValue = 4L, hasDefaultValue = true),
                            DynamoParamDecl("f32", DynamoType.F32, defaultValue = 1.5f, hasDefaultValue = true),
                            DynamoParamDecl("f64", DynamoType.F64, defaultValue = Double.NaN, hasDefaultValue = true),
                            DynamoParamDecl("nul", DynamoType.Nullable(DynamoType.Str), defaultValue = null, hasDefaultValue = true),
                            DynamoParamDecl("dyn", DynamoType.Dynamic, defaultValue = "x", hasDefaultValue = true)
                        ),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "withCtrl",
                    function = DynamoIrBuilder(
                        "withCtrl",
                        "withCtrl",
                        listOf(DynamoParamDecl("c", DynamoType.Ref("com.nexustools.jitdynamo.wrapper.DynamoClassController"))),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            nestedClasses = listOf(DynamoClassDecl("NestedPublic"))
        )

        val collisionRuntimeCls = DynamoClassDecl(name = "Runtime")
        val collisionFacadeCls = DynamoClassDecl(name = "RuntimeFacade")
        val f32Enum = DynamoEnumDecl(
            name = "F32Enum",
            backingType = DynamoType.F32,
            entries = listOf(DynamoEnumEntryDecl("HALF", 0.5f)),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "withRt",
                    function = DynamoIrBuilder("withRt", "withRt", listOf(DynamoParamDecl("r", DynamoType.Ref("SomeRuntime"))), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val iface = DynamoInterfaceDecl(
            name = "PropApi",
            properties = listOf(
                DynamoFieldDecl("ro", DynamoType.I32, modifiers = setOf(DynamoModifier.READONLY)),
                DynamoFieldDecl("rw", DynamoType.Str)
            )
        )

        val ns = DynamoNamespaceDecl(
            name = "BlankNs",
            properties = listOf(
                DynamoFieldDecl("roNs", DynamoType.I32, modifiers = setOf(DynamoModifier.READONLY), getterFunctionId = "gFn"),
                DynamoFieldDecl("rwNs", DynamoType.Str, setterFunctionId = "sFn")
            ),
            interfaces = listOf(iface),
            enums = listOf(f32Enum),
            classes = listOf(baseNoZeroCtor, childDefault)
        )

        val mod = DynamoModule(
            name = "",
            packageName = "",
            classes = listOf(baseNoZeroCtor, childDefault, collisionRuntimeCls, collisionFacadeCls),
            interfaces = listOf(iface),
            enums = listOf(f32Enum),
            namespaces = listOf(ns),
            functions = listOf(
                DynamoIrBuilder("gFn", "gFn", returnType = DynamoType.Str).apply { createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "g"); ret(r) }.build(),
                DynamoIrBuilder("sFn", "sFn", listOf(DynamoParamDecl("v", DynamoType.Str)), DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
            ),
            constants = mapOf("B" to 1.toByte(), "S" to 2.toShort(), "F" to 1.5f, "OBJ" to Any())
        )

        val ktO0 = KotlinClassWrapperGenerator(KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0), DynamoOptimizationLevel.O0)
            .generate(mod, DynamoWrapperMode.COMPILED_BACKED)
        expect("DynamoScriptRuntime.kt" in ktO0).toBe(true)
        expect(ktO0.getValue("Child.kt").contains("controller.createInstanceHandle(\"Child\")")).toBe(true)
        expect(ktO0.getValue("Child.kt").contains("xs.toTypedArray()")).toBe(true)

        val javaO0 = JavaClassWrapperGenerator(JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0), DynamoOptimizationLevel.O0)
            .generate(mod, DynamoWrapperMode.COMPILED_BACKED)
        expect("DynamoScriptRuntime.java" in javaO0).toBe(true)
        expect(javaO0.getValue("F32Enum.java").contains("Float.compare")).toBe(true)

        expect(KotlinClassWrapperGenerator().generate(mod, DynamoWrapperMode.STANDALONE_AOT).isEmpty()).toBe(false)
        expect(JavaClassWrapperGenerator().generate(mod, DynamoWrapperMode.STANDALONE_AOT).isEmpty()).toBe(false)
    }

    it("controllerOverloadResolutionTierSwitchHotReloadAndHandleFallbacks") {
        val mTypeOverload = { id: String, name: String, paramType: DynamoType, retTag: String ->
            DynamoMethodDecl(
                name,
                function = DynamoIrBuilder(id, name, listOf(DynamoParamDecl("p", paramType)), DynamoType.Str).apply {
                    createBlock("entry")
                    val r = allocReg(DynamoType.Str)
                    constStr(r, retTag)
                    ret(r)
                }.build()
            )
        }

        val dummyCls = DynamoClassDecl(
            name = "OverloadTarget",
            staticFields = listOf(DynamoFieldDecl("SF_NULL", DynamoType.Dynamic)),
            constants = mapOf("CONST_ONLY" to "const_val"),
            methods = listOf(
                mTypeOverload("m_bool", "pick", DynamoType.Bool, "bool"),
                mTypeOverload("m_i8", "pick", DynamoType.I8, "i8"),
                mTypeOverload("m_i64", "pick", DynamoType.I64, "i64"),
                mTypeOverload("m_f64", "pick", DynamoType.F64, "f64"),
                mTypeOverload("m_arr", "pick", DynamoType.ArrayOf(DynamoType.I32), "arr"),
                mTypeOverload("m_map", "pick", DynamoType.MapOf(DynamoType.Str, DynamoType.I32), "map"),
                mTypeOverload("m_ref", "pick", DynamoType.Ref("com.acme.Token"), "ref"),
                mTypeOverload("m_gen", "pick", DynamoType.GenericRef("com.acme.Box", listOf(DynamoType.I32)), "gen"),
                mTypeOverload("m_union", "pick", DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)), "union"),
                mTypeOverload("m_null", "pickNull", DynamoType.Nullable(DynamoType.Str), "nullable"),
                mTypeOverload("m_byref", "pickByRef", DynamoType.ByRef(DynamoType.I32), "byref"),
                mTypeOverload("m_tv", "pickTv", DynamoType.TypeVar("T"), "tv"),
                mTypeOverload("m_fn", "pickFn", DynamoType.FunctionType(emptyList(), DynamoType.Void), "fn"),
                DynamoMethodDecl(
                    "pickVar",
                    function = DynamoIrBuilder("m_var", "pickVar", listOf(DynamoParamDecl("xs", DynamoType.ArrayOf(DynamoType.Str), isVariadic = true)), DynamoType.Str).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.Str)
                        constStr(r, "var")
                        ret(r)
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "sOver",
                    function = DynamoIrBuilder("s1", "sOver", listOf(DynamoParamDecl("x", DynamoType.I32)), DynamoType.I32).apply {
                        createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 1); ret(r)
                    }.build()
                ),
                DynamoMethodDecl(
                    "sOver",
                    function = DynamoIrBuilder("s2", "sOver", listOf(DynamoParamDecl("x", DynamoType.Str)), DynamoType.I32).apply {
                        createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 2); ret(r)
                    }.build()
                )
            )
        )

        val en = DynamoEnumDecl(
            name = "EnumTarget",
            staticMethods = listOf(
                DynamoMethodDecl("eStat", function = DynamoIrBuilder("eStat", "eStat", returnType = DynamoType.Str).apply {
                    createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "enumStat"); ret(r)
                }.build())
            )
        )

        val module = DynamoModule(
            name = "CtrlCov",
            classes = listOf(dummyCls),
            enums = listOf(en),
            functions = listOf(
                DynamoIrBuilder("ovFn1", "ovFn", listOf(DynamoParamDecl("a", DynamoType.I32)), DynamoType.I32).apply {
                    createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 11); ret(r)
                }.build(),
                DynamoIrBuilder("ovFn2", "ovFn", listOf(DynamoParamDecl("a", DynamoType.Str)), DynamoType.I32).apply {
                    createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 22); ret(r)
                }.build()
            )
        )

        val hooks = DynamoDefaultRuntimeHooks()
        val ctrl = DynamoClassController(module, hooks, DynamoExecutionTier.INTERPRETER)
        expect(DynamoExecutionTier.INTERPRETER in ctrl.supportedTiers()).toBe(true)
        expect(ctrl.exportNativeCodeInfo().tier).toBe(DynamoExecutionTier.INTERPRETER)

        val handle = ctrl.createInstanceHandle("OverloadTarget")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(true))).toBe("bool")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(1.toByte()))).toBe("i8")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(99L))).toBe("i64")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(1.25))).toBe("f64")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(listOf(1, 2)))).toBe("arr")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(mapOf("a" to 1)))).toBe("map")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf("hello"))).toBe("union")
        val tokHandle = ctrl.createInstanceHandle("com.acme.Token")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(tokHandle))).toBe("ref")
        val boxHandle = ctrl.createInstanceHandle("com.acme.Box")
        expect(ctrl.invokeMethod(handle, "pick", arrayOf(boxHandle))).toBe("gen")
        expect(ctrl.invokeMethod(handle, "pickNull", arrayOf(null))).toBe("nullable")
        expect(ctrl.invokeMethod(handle, "pickByRef", arrayOf(5))).toBe("byref")
        expect(ctrl.invokeMethod(handle, "pickTv", arrayOf("x"))).toBe("tv")
        expect(ctrl.invokeMethod(handle, "pickFn", arrayOf("x"))).toBe("fn")
        expect(ctrl.invokeMethod(handle, "pickVar", arrayOf("a", "b"))).toBe("var")
        expect(ctrl.invokeMethod(handle, "pickVar", arrayOf())).toBe("var")

        expect(ctrl.invokeFunction("ovFn", arrayOf(3))).toBe(11)
        expect(ctrl.invokeFunction("ovFn", arrayOf("s"))).toBe(22)
        expect(ctrl.invokeStatic("OverloadTarget", "sOver", arrayOf(3))).toBe(1)
        expect(ctrl.invokeStatic("OverloadTarget", "sOver", arrayOf("s"))).toBe(2)
        expect(ctrl.invokeStatic("EnumTarget", "eStat")).toBe("enumStat")
        expect(ctrl.readStaticField("OverloadTarget", "CONST_ONLY")).toBe("const_val")
        expect(ctrl.readStaticField("OverloadTarget", "MISSING")).toBeNull()
        expect { ctrl.invokeStatic("MissingCls", "missingFn") }.toThrow(DynamoException::class)

        ctrl.writeDynamicProperty(handle, "dynK", 123)
        expect(ctrl.readDynamicProperty(handle, "dynK")).toBe(123)
        expect(handle.readDynamoSlot(999)).toBeNull()
        handle.writeDynamoSlot(999, "ignored")
        val rawHandle = DynamoInstanceHandle("RawOnly", hooks)
        expect { rawHandle.invokeMethod("noSuchMethod") }.toThrow(DynamoException::class)

        ctrl.hotReload(module)
        expect(ctrl.reloadVersion).toBe(1L)
        ctrl.switchTier(DynamoExecutionTier.INTERPRETER)
        expect(ctrl.exportJvmClassBytes()).toBeNotNull()

        val edgeModule = DynamoModule(
            name = "EdgeMod",
            packageName = "com.acme.edge",
            classes = listOf(
                DynamoClassDecl(
                    name = "ExportedByDecl",
                    packageName = "com.acme.edge",
                    isExported = false,
                    nestedClasses = listOf(DynamoClassDecl("HiddenNested", isExported = false))
                ),
                DynamoClassDecl(
                    name = "HiddenPriv",
                    packageName = "com.acme.edge",
                    visibility = DynamoVisibility.PRIVATE
                ),
                DynamoClassDecl(
                    name = "EmptyStatics",
                    packageName = "com.acme.edge",
                    constants = mapOf("C" to Any())
                )
            ),
            interfaces = listOf(
                DynamoInterfaceDecl("HiddenIface", isExported = false),
                DynamoInterfaceDecl("VisibleIface", isExported = true, constants = mapOf("S" to "ok", "C_DYN" to Any()))
            ),
            enums = listOf(
                DynamoEnumDecl("HiddenEnum", isExported = false),
                DynamoEnumDecl(
                    "OpsEnum",
                    packageName = "com.acme.edge",
                    entries = listOf(DynamoEnumEntryDecl("ONE")),
                    methods = listOf(
                        DynamoMethodDecl(
                            "asyncOp",
                            function = DynamoIrBuilder(
                                "OpsEnum_asyncOp",
                                "asyncOp",
                                listOf(
                                    DynamoParamDecl("tag", DynamoType.Str, defaultValue = "d", hasDefaultValue = true)
                                ),
                                DynamoType.Str,
                                isAsync = true
                            ).apply {
                                createBlock("e")
                                val r = allocReg(DynamoType.Str)
                                loadParam(r, 0)
                                ret(r)
                            }.build()
                        ),
                        DynamoMethodDecl(
                            "voidOp",
                            function = DynamoIrBuilder("OpsEnum_voidOp", "voidOp", returnType = DynamoType.Void).apply {
                                createBlock("e")
                                retVoid()
                            }.build()
                        )
                    )
                )
            ),
            functions = listOf(
                DynamoIrBuilder(
                    "nsIdFn",
                    "nsOrig",
                    listOf(
                        DynamoParamDecl("c", DynamoType.Ref("com.nexustools.jitdynamo.wrapper.DynamoClassController")),
                        DynamoParamDecl("v", DynamoType.Str, defaultValue = "x", hasDefaultValue = true)
                    ),
                    DynamoType.Void,
                    isAsync = true,
                    annotations = listOf(DynamoAnnotation("kotlin.Suppress", mapOf("names" to "UNUSED")), DynamoAnnotation("Bad Name!"))
                ).apply { createBlock("e"); retVoid() }.build(),
                DynamoIrBuilder("topVoid", "topVoid", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()
            ),
            topLevelInit = DynamoIrBuilder("__initVoid", "__init", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build(),
            exportDecls = listOf(DynamoExportDecl("ExportedByDecl", "ExportedByDecl", DynamoExportKind.CLASS))
        )

        val ktEdge = KotlinClassWrapperGenerator().generate(edgeModule)
        expect("com/acme/edge/ExportedByDecl.kt" in ktEdge).toBe(true)
        expect("com/acme/edge/HiddenPriv.kt" in ktEdge).toBe(false)
        expect("com/acme/edge/HiddenIface.kt" in ktEdge).toBe(false)
        expect("com/acme/edge/HiddenEnum.kt" in ktEdge).toBe(false)
        expect(ktEdge.getValue("com/acme/edge/ExportedByDecl.kt").contains("HiddenNested")).toBe(false)
        expect(ktEdge.getValue("com/acme/edge/OpsEnum.kt").contains("suspend fun asyncOp(")).toBe(true)

        val javaEdge = JavaClassWrapperGenerator().generate(edgeModule)
        expect("com/acme/edge/ExportedByDecl.java" in javaEdge).toBe(true)
        expect("com/acme/edge/HiddenPriv.java" in javaEdge).toBe(false)
        expect(javaEdge.getValue("com/acme/edge/ExportedByDecl.java").contains("HiddenNested")).toBe(false)
        expect(javaEdge.getValue("com/acme/edge/OpsEnum.java").contains("CompletableFuture<String> asyncOp(")).toBe(true)

        val edgeCtrl = DynamoClassController(edgeModule, hooks, DynamoExecutionTier.INTERPRETER)
        expect(edgeCtrl.invokeMethod(edgeCtrl.createInstanceHandle("OpsEnum"), "asyncOp", arrayOf("d"))).toBe("d")
        expect(edgeCtrl.readStaticField("EmptyStatics", "MISSING")).toBeNull()
        val badOverload = DynamoIrBuilder("ov_pair", "ov_pair", listOf(DynamoParamDecl("a", DynamoType.Str), DynamoParamDecl("b", DynamoType.I32)), DynamoType.Str).apply {
            createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "pair"); ret(r)
        }.build()
        val m2 = DynamoModule(
            "ArityMod",
            classes = listOf(
                DynamoClassDecl(
                    "T",
                    methods = listOf(
                        DynamoMethodDecl("ov", function = badOverload),
                        DynamoMethodDecl("ov", function = DynamoIrBuilder("ov_0", "ov", returnType = DynamoType.Str).apply {
                            createBlock("e"); val r = allocReg(DynamoType.Str); constStr(r, "zero"); ret(r)
                        }.build())
                    )
                )
            )
        )
        val arityCtrl = DynamoClassController(m2, hooks, DynamoExecutionTier.INTERPRETER)
        val tHandle = arityCtrl.createInstanceHandle("T")
        expect(arityCtrl.invokeMethod(tHandle, "ov", emptyArray())).toBe("zero")
        expect(arityCtrl.invokeMethod(tHandle, "ov", arrayOf(123, 3.14))).toBe("pair")
    }
}
