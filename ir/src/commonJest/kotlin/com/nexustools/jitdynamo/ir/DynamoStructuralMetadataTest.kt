package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoStructuralMetadataSuite = jestSuite("DynamoStructuralMetadataTest") {
    val verifier = DynamoIrVerifier()

    fun simpleVoidFn(id: String, nested: List<DynamoFunctionDecl> = emptyList()): DynamoFunctionDecl =
        DynamoFunctionDecl(
            id = id,
            name = id,
            params = emptyList(),
            returnType = DynamoType.Void,
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            registerCount = 0,
            registerTypes = emptyList(),
            nestedFunctions = nested
        )

    it("namespaceAndModuleCollectAllFunctionsAcrossNestedClassesAndNamespaces") {
        val nestedClsCtor = simpleVoidFn("nested_cls_ctor")
        val nestedClsMethod = simpleVoidFn("nested_cls_method")
        val nestedCls = DynamoClassDecl(
            name = "Inner",
            packageName = "app.model",
            constructors = listOf(DynamoConstructorDecl(function = nestedClsCtor)),
            methods = listOf(DynamoMethodDecl("innerRun", function = nestedClsMethod)),
            visibility = DynamoVisibility.INTERNAL,
            isExported = false,
            traits = listOf("Printable")
        )

        val outerClsMethod = simpleVoidFn("outer_cls_method")
        val outerCls = DynamoClassDecl(
            name = "Outer",
            packageName = "app.model",
            methods = listOf(DynamoMethodDecl("outerRun", function = outerClsMethod)),
            nestedClasses = listOf(nestedCls),
            docComment = "Outer class doc"
        )

        val nsLeafFn = simpleVoidFn("ns_leaf_fn", nested = listOf(simpleVoidFn("ns_leaf_fn_inner")))
        val nsLeafEnumMethod = simpleVoidFn("ns_leaf_enum_m")
        val nsLeaf = DynamoNamespaceDecl(
            name = "Leaf",
            canonicalName = "App\\Leaf",
            originalName = "Leaf",
            functions = listOf(nsLeafFn),
            enums = listOf(
                DynamoEnumDecl(
                    name = "Mode",
                    methods = listOf(DynamoMethodDecl("label", function = nsLeafEnumMethod))
                )
            ),
            constants = mapOf("FLAG" to true),
            properties = listOf(
                DynamoFieldDecl(
                    name = "prop",
                    type = DynamoType.Str,
                    isOptional = true,
                    docComment = "Optional prop"
                )
            ),
            exports = listOf(DynamoExportDecl("Mode", "Mode", DynamoExportKind.ENUM)),
            reExports = listOf(DynamoReExportDecl("./other", isWildcard = true)),
            docComment = "Leaf namespace",
            sourceSpan = DynamoSourceSpan("leaf.src", 1)
        )

        val nsRootFn = simpleVoidFn("ns_root_fn")
        val nsRootClsMethod = simpleVoidFn("ns_root_cls_method")
        val nsRoot = DynamoNamespaceDecl(
            name = "App",
            namespaces = listOf(nsLeaf),
            classes = listOf(
                DynamoClassDecl(
                    name = "Service",
                    methods = listOf(DynamoMethodDecl("serve", function = nsRootClsMethod))
                )
            ),
            functions = listOf(nsRootFn)
        )

        expect(nsRoot.allFunctions().map { it.id }).toEqual(
            listOf("ns_root_fn", "ns_root_cls_method", "ns_leaf_fn", "ns_leaf_fn_inner", "ns_leaf_enum_m")
        )

        val module = DynamoModule(
            name = "structural_mod",
            classes = listOf(outerCls),
            namespaces = listOf(nsRoot),
            exportDecls = listOf(
                DynamoExportDecl("Outer", "Outer", DynamoExportKind.CLASS, isDefault = true),
                DynamoExportDecl("nsFn", "ns_root_fn", DynamoExportKind.FUNCTION)
            ),
            reExports = listOf(
                DynamoReExportDecl("./dep", exportedName = "depFn", localName = "localDepFn")
            ),
            sourceLanguage = "php",
            moduleFormat = "esm",
            reflectionMetadata = DynamoReflectionMetadata(originalName = "structural_mod", sourceLanguage = "php"),
            defaultHooksFactoryFqn = "com.example.Hooks",
            compiledRegexPool = listOf(DynamoRegexDescriptor("^[a-z]+$", "i", DynamoRegexDialect.PCRE)),
            formatTemplatePool = listOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d", listOf("%s", ":", "%d"))),
            byteBlobs = listOf(byteArrayOf(1, 2, 3))
        )

        expect(module.allFunctions().map { it.id }).toEqual(
            listOf(
                "outer_cls_method",
                "nested_cls_ctor",
                "nested_cls_method",
                "ns_root_fn",
                "ns_root_cls_method",
                "ns_leaf_fn",
                "ns_leaf_fn_inner",
                "ns_leaf_enum_m"
            )
        )
        verifier.verifyModule(module)
    }

    it("metadataModelsAndExtendedDeclDefaultsWork") {
        val exportDefault = DynamoExportDecl("default", "MyClass", DynamoExportKind.CLASS, isDefault = true)
        expect(exportDefault.kind).toBe(DynamoExportKind.CLASS)
        expect(exportDefault.isDefault).toBe(true)

        val reExport = DynamoReExportDecl("./mod", exportedName = "foo", localName = "bar", isWildcard = false)
        expect(reExport.fromModule).toBe("./mod")
        expect(reExport.exportedName).toBe("foo")
        expect(reExport.localName).toBe("bar")
        expect(reExport.isWildcard).toBe(false)

        val reflNoNs = DynamoReflectionMetadata(originalName = "User")
        expect(reflNoNs.canonicalName).toBe("User")
        expect(reflNoNs.originalQualifiedName).toBe("User")

        val reflWithNs = DynamoReflectionMetadata(
            originalName = "User",
            canonicalName = "App_Model_User",
            originalNamespace = "App\\Model",
            docComment = "User entity",
            sourceLanguage = "php",
            attributes = mapOf("table" to "users")
        )
        expect(reflWithNs.originalQualifiedName).toBe("App\\Model.User")
        expect(reflWithNs.attributes["table"]).toBe("users")

        val effects = DynamoFunctionEffects(
            isPure = true,
            isReadOnly = true,
            isNoThrow = true,
            isNoAlloc = true,
            isLeaf = true,
            isTailRecursive = true,
            isInlineCandidate = true,
            isNeverInline = false,
            mayMutateGlobals = false,
            mayEscapeArgs = false
        )
        expect(effects.isPure).toBe(true)
        expect(effects.mayMutateGlobals).toBe(false)

        val regex = DynamoRegexDescriptor(
            pattern = "(?<id>\\d+)",
            flags = "u",
            dialect = DynamoRegexDialect.PCRE,
            delimiter = '#',
            namedGroups = mapOf("id" to 1)
        )
        expect(regex.dialect).toBe(DynamoRegexDialect.PCRE)
        expect(regex.delimiter).toBe('#')
        expect(regex.namedGroups["id"]).toBe(1)

        val fmt = DynamoFormatTemplateDescriptor(
            kind = DynamoFormatTemplateKind.PACK,
            rawPattern = "N2a4",
            segments = listOf("N2", "a4")
        )
        expect(fmt.kind).toBe(DynamoFormatTemplateKind.PACK)
        expect(fmt.segments.size).toBe(2)

        val frame = DynamoStackFrameDescriptor(
            canonicalId = "App_User_getName",
            originalClassName = "User",
            originalFunctionName = "getName",
            originalNamespace = "App",
            sourceFile = "User.php",
            isStatic = false,
            callKind = "method"
        )
        expect(frame.originalClassName).toBe("User")
        expect(frame.callKind).toBe("method")

        val param = DynamoParamDecl("limit", DynamoType.I32, defaultValue = 10, hasDefaultValue = true)
        expect(param.hasDefaultValue).toBe(true)
        expect(param.defaultValue).toBe(10)

        val field = DynamoFieldDecl("nickname", DynamoType.Str, isOptional = true, reflection = reflNoNs, docComment = "Nick")
        expect(field.isOptional).toBe(true)
        expect(field.docComment).toBe("Nick")

        val iface = DynamoInterfaceDecl(
            name = "Repository",
            visibility = DynamoVisibility.INTERNAL,
            isExported = false,
            typeParameters = listOf("T"),
            properties = listOf(field),
            reflection = reflWithNs,
            docComment = "Repo"
        )
        expect(iface.typeParameters).toEqual(listOf("T"))
        expect(iface.properties.size).toBe(1)
        expect(iface.isExported).toBe(false)

        val enumDecl = DynamoEnumDecl(
            name = "Status",
            visibility = DynamoVisibility.PROTECTED,
            isExported = false,
            reflection = reflNoNs,
            docComment = "Status enum"
        )
        expect(enumDecl.visibility).toBe(DynamoVisibility.PROTECTED)
        expect(enumDecl.docComment).toBe("Status enum")
    }

    it("newDynamoTypesAndRegisterClassMappings") {
        val primitives = listOf(DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.F32)
        expect(DynamoType.I8.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.U8.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.I16.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.F32.isPrimitiveNumeric()).toBe(true)

        expect(DynamoType.I8.isIntegerLike()).toBe(true)
        expect(DynamoType.U8.isIntegerLike()).toBe(true)
        expect(DynamoType.I16.isIntegerLike()).toBe(true)
        expect(DynamoType.F32.isIntegerLike()).toBe(false)
        expect(DynamoType.F32.isFloatingPoint()).toBe(true)

        expect(DynamoRegisterClass.fromType(DynamoType.I8)).toBe(DynamoRegisterClass.INT_GPR)
        expect(DynamoRegisterClass.fromType(DynamoType.U8)).toBe(DynamoRegisterClass.INT_GPR)
        expect(DynamoRegisterClass.fromType(DynamoType.I16)).toBe(DynamoRegisterClass.INT_GPR)
        expect(DynamoRegisterClass.fromType(DynamoType.F32)).toBe(DynamoRegisterClass.FP_REG)

        val generic = DynamoType.GenericRef("List", listOf(DynamoType.I32))
        val union = DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str))
        val map = DynamoType.MapOf(DynamoType.Str, generic)
        val tuple = DynamoType.Tuple(primitives)
        val typeVar = DynamoType.TypeVar("T", listOf(DynamoType.Ref("Comparable")))

        for (t in listOf(generic, union, map, tuple, typeVar)) {
            expect(t.isPrimitiveNumeric()).toBe(false)
            expect(t.isIntegerLike()).toBe(false)
            expect(t.isFloatingPoint()).toBe(false)
            expect(DynamoRegisterClass.fromType(t)).toBe(DynamoRegisterClass.OBJ_REF)
        }
    }

    it("constantPoolAndFunctionDeclEqualityIncludeAllPoolsAndMetadata") {
        val regex = DynamoRegexDescriptor("\\d+", "g", DynamoRegexDialect.ECMASCRIPT)
        val template = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.DATE, "Y-m-d", listOf("Y", "-", "m", "-", "d"))
        val poolA = DynamoConstantPool(
            ints = longArrayOf(1L, 2L),
            doubles = doubleArrayOf(3.5),
            strings = arrayOf("a"),
            symbols = arrayOf("sym"),
            byteBlobs = arrayOf(byteArrayOf(0x10, 0x20)),
            regexDescriptors = arrayOf(regex),
            formatTemplates = arrayOf(template)
        )
        val poolB = DynamoConstantPool(
            ints = longArrayOf(1L, 2L),
            doubles = doubleArrayOf(3.5),
            strings = arrayOf("a"),
            symbols = arrayOf("sym"),
            byteBlobs = arrayOf(byteArrayOf(0x10, 0x20)),
            regexDescriptors = arrayOf(regex.copy()),
            formatTemplates = arrayOf(template.copy())
        )
        val poolDiffBlob = DynamoConstantPool(
            ints = longArrayOf(1L, 2L),
            doubles = doubleArrayOf(3.5),
            strings = arrayOf("a"),
            symbols = arrayOf("sym"),
            byteBlobs = arrayOf(byteArrayOf(0x10, 0x21)),
            regexDescriptors = arrayOf(regex),
            formatTemplates = arrayOf(template)
        )

        expect(poolA).toEqual(poolB)
        expect(poolA.hashCode()).toBe(poolB.hashCode())
        expect(poolA).not.toEqual(poolDiffBlob)
        expect(poolA).not.toEqual(DynamoConstantPool.EMPTY)

        val fnA = simpleVoidFn("eq_fn").copy(
            constantPool = poolA,
            visibility = DynamoVisibility.INTERNAL,
            isExported = false,
            typeParameters = listOf("T"),
            effects = DynamoFunctionEffects(isPure = true, isNoThrow = true)
        )
        val fnB = fnA.copy(constantPool = poolB)
        expect(fnA).toEqual(fnB)
        expect(fnA.hashCode()).toBe(fnB.hashCode())

        expect(fnA).not.toEqual(fnA.copy(constantPool = poolDiffBlob))
        expect(fnA).not.toEqual(fnA.copy(visibility = DynamoVisibility.PUBLIC))
        expect(fnA).not.toEqual(fnA.copy(isExported = true))
        expect(fnA).not.toEqual(fnA.copy(typeParameters = listOf("U")))
        expect(fnA).not.toEqual(fnA.copy(effects = DynamoFunctionEffects()))
    }

    it("builderInternsNewConstantsEmitsNewInstructionsAndAttachesMetadata") {
        val effects = DynamoFunctionEffects(isPure = true, isNoThrow = true, mayMutateGlobals = false)
        val refl = DynamoReflectionMetadata(originalName = "buildThing", originalNamespace = "Pkg", sourceLanguage = "ts")
        val frame = DynamoStackFrameDescriptor("Pkg_buildThing", originalFunctionName = "buildThing", originalNamespace = "Pkg")
        val ann = DynamoAnnotation("Pure")

        val builder = DynamoIrBuilder(
            id = "Pkg_buildThing",
            name = "buildThing",
            params = listOf(DynamoParamDecl("input", DynamoType.Dynamic)),
            returnType = DynamoType.Str,
            visibility = DynamoVisibility.PROTECTED,
            isExported = false,
            typeParameters = listOf("K"),
            effects = effects,
            reflection = refl,
            frameDescriptor = frame,
            annotations = listOf(ann),
            docComment = "Builds thing"
        )

        val rIn = builder.allocReg(DynamoType.Dynamic)
        val rBytes1 = builder.allocReg(DynamoType.Dynamic)
        val rBytes2 = builder.allocReg(DynamoType.Dynamic)
        val rRegex1 = builder.allocReg(DynamoType.Dynamic)
        val rRegex2 = builder.allocReg(DynamoType.Dynamic)
        val rFmt1 = builder.allocReg(DynamoType.Dynamic)
        val rFmt2 = builder.allocReg(DynamoType.Dynamic)
        val rOut = builder.allocReg(DynamoType.Str)
        val rFail = builder.allocReg(DynamoType.Str)

        val entry = builder.createBlock("entry")
        val pass = builder.createBlock("pass")
        val fail = builder.createBlock("fail")

        val rawBytes = byteArrayOf(0x41, 0x42, 0x43)
        val regex = DynamoRegexDescriptor("[a-z]+", "i")
        val fmt = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s-%s", listOf("%s", "-", "%s"))

        builder.switchToBlock(entry)
        builder.loadParam(rIn, 0)
        builder.constBytes(rBytes1, rawBytes, line = 10)
        rawBytes[0] = 0x7F
        builder.constBytes(rBytes2, byteArrayOf(0x41, 0x42, 0x43), line = 11)
        builder.loadPrecompiledRegex(rRegex1, regex, line = 12)
        builder.loadPrecompiledRegex(rRegex2, regex.copy(), line = 13)
        builder.loadFormatTemplate(rFmt1, fmt, line = 14)
        builder.loadFormatTemplate(rFmt2, fmt.copy(), line = 15)
        val guardInstr = builder.guardType(rIn, DynamoType.Str, pass, fail, line = 16)

        builder.switchToBlock(pass)
        builder.strConcatN(rOut, intArrayOf(rIn, rFmt1), line = 17)
        builder.ret(rOut, line = 18)

        builder.switchToBlock(fail)
        builder.constStr(rFail, "fallback", line = 19)
        builder.ret(rFail, line = 20)

        val fn = builder.build()
        verifier.verify(fn)

        expect(fn.constantPool.byteBlobs.size).toBe(1)
        expect(byteArrayOf(0x41, 0x42, 0x43).contentEquals(fn.constantPool.byteBlobs[0])).toBe(true)
        expect(fn.constantPool.regexDescriptors.size).toBe(1)
        expect(fn.constantPool.formatTemplates.size).toBe(1)

        expect(fn.visibility).toBe(DynamoVisibility.PROTECTED)
        expect(fn.isExported).toBe(false)
        expect(fn.typeParameters).toEqual(listOf("K"))
        expect(fn.effects).toEqual(effects)
        expect(fn.reflection).toEqual(refl)
        expect(fn.frameDescriptor).toEqual(frame)
        expect(fn.annotations).toEqual(listOf(ann))
        expect(fn.docComment).toBe("Builds thing")

        expect(DynamoOpcode.CONST_BYTES.isPure()).toBe(true)
        expect(DynamoOpcode.LOAD_PRECOMPILED_REGEX.isPure()).toBe(true)
        expect(DynamoOpcode.LOAD_FORMAT_TEMPLATE.isPure()).toBe(true)
        expect(DynamoOpcode.STR_CONCAT_N.isPure()).toBe(true)
        expect(DynamoOpcode.GUARD_TYPE.isTerminator()).toBe(true)
        expect(guardInstr.successorBlocks()).toEqual(listOf(pass, fail))

        val liveIn = DynamoLivenessAnalyzer().computeBlockLiveIn(fn)
        expect(rFmt1 in liveIn[pass]).toBe(true)
        expect(rIn in liveIn[pass]).toBe(true)
    }

    it("verifierRejectsInvalidNewInstructionOperands") {
        val badBytesIdx = DynamoFunctionDecl(
            id = "badBytes",
            name = "badBytes",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.CONST_BYTES, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        expect { verifier.verify(badBytesIdx) }.toThrow(DynamoIrVerificationException::class)

        val badRegexIdx = DynamoFunctionDecl(
            id = "badRegex",
            name = "badRegex",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        expect { verifier.verify(badRegexIdx) }.toThrow(DynamoIrVerificationException::class)

        val badFmtIdx = DynamoFunctionDecl(
            id = "badFmt",
            name = "badFmt",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        expect { verifier.verify(badFmtIdx) }.toThrow(DynamoIrVerificationException::class)

        val badConcatDst = DynamoFunctionDecl(
            id = "badConcatDst",
            name = "badConcatDst",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = -1, argRegs = intArrayOf(0)),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Str)
        )
        expect { verifier.verify(badConcatDst) }.toThrow(DynamoIrVerificationException::class)

        val badConcatArg = DynamoFunctionDecl(
            id = "badConcatArg",
            name = "badConcatArg",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = 0, argRegs = intArrayOf(9)),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Str)
        )
        expect { verifier.verify(badConcatArg) }.toThrow(DynamoIrVerificationException::class)

        val badGuardMissingSrc = DynamoFunctionDecl(
            id = "badGuardSrc",
            name = "badGuardSrc",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(
                            DynamoOpcode.GUARD_TYPE,
                            srcA = -1,
                            targetBlock = 0,
                            falseBlock = 0,
                            typeArg = DynamoType.Str
                        )
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        expect { verifier.verify(badGuardMissingSrc) }.toThrow(DynamoIrVerificationException::class)

        val badGuardPassBlock = badGuardMissingSrc.copy(
            id = "badGuardPass",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(
                            DynamoOpcode.GUARD_TYPE,
                            srcA = 0,
                            targetBlock = 4,
                            falseBlock = 0,
                            typeArg = DynamoType.Str
                        )
                    )
                )
            )
        )
        expect { verifier.verify(badGuardPassBlock) }.toThrow(DynamoIrVerificationException::class)

        val badGuardFailBlock = badGuardMissingSrc.copy(
            id = "badGuardFail",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(
                            DynamoOpcode.GUARD_TYPE,
                            srcA = 0,
                            targetBlock = 0,
                            falseBlock = -1,
                            typeArg = DynamoType.Str
                        )
                    )
                )
            )
        )
        expect { verifier.verify(badGuardFailBlock) }.toThrow(DynamoIrVerificationException::class)

        val badGuardMissingType = badGuardMissingSrc.copy(
            id = "badGuardType",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(
                            DynamoOpcode.GUARD_TYPE,
                            srcA = 0,
                            targetBlock = 0,
                            falseBlock = 0,
                            typeArg = null
                        )
                    )
                )
            )
        )
        expect { verifier.verify(badGuardMissingType) }.toThrow(DynamoIrVerificationException::class)
    }

    it("precompiledArtifactDescriptorCacheEntryAndLoadPrecompiledObjectWork") {
        val rawPayload = byteArrayOf(0x01, 0x02, 0x03)
        val artA = DynamoPrecompiledArtifactDescriptor(
            kindTag = "template",
            key = "views/home",
            payload = mapOf("version" to 1, "strict" to true),
            binaryPayload = rawPayload
        )
        val artB = DynamoPrecompiledArtifactDescriptor(
            kindTag = "template",
            key = "views/home",
            payload = mapOf("version" to 1, "strict" to true),
            binaryPayload = byteArrayOf(0x01, 0x02, 0x03)
        )
        val artDiff = artA.copy(binaryPayload = byteArrayOf(0x01, 0x02, 0x04))

        expect(artA).toEqual(artB)
        expect(artA.hashCode()).toBe(artB.hashCode())
        expect(artA).not.toEqual(artDiff)

        val poolA = DynamoConstantPool(precompiledArtifacts = arrayOf(artA))
        val poolB = DynamoConstantPool(precompiledArtifacts = arrayOf(artB))
        val poolDiff = DynamoConstantPool(precompiledArtifacts = arrayOf(artDiff))
        expect(poolA).toEqual(poolB)
        expect(poolA.hashCode()).toBe(poolB.hashCode())
        expect(poolA).not.toEqual(poolDiff)

        expect(DynamoOpcode.LOAD_PRECOMPILED_OBJECT.isPure()).toBe(true)

        val builder = DynamoIrBuilder("load_artifact_fn", returnType = DynamoType.Dynamic)
        val rObj1 = builder.allocReg(DynamoType.Dynamic)
        val rObj2 = builder.allocReg(DynamoType.Dynamic)
        val idx1 = builder.loadPrecompiledObject(rObj1, artA, line = 12)
        val rawBeforeMut = rawPayload.copyOf()
        rawPayload[0] = 0x7E
        val idx2 = builder.loadPrecompiledObject(rObj2, artB, line = 13)
        val idx3 = builder.addPrecompiledArtifact(artDiff)
        builder.ret(rObj1, line = 14)

        expect(idx1).toBe(0)
        expect(idx2).toBe(0)
        expect(idx3).toBe(1)

        val fn = builder.build()
        verifier.verify(fn)
        expect(fn.constantPool.precompiledArtifacts.size).toBe(2)
        expect(rawBeforeMut.contentEquals(fn.constantPool.precompiledArtifacts[0].binaryPayload)).toBe(true)
        expect(fn.blocks[0].instructions[0].opcode).toBe(DynamoOpcode.LOAD_PRECOMPILED_OBJECT)
        expect(fn.blocks[0].instructions[0].constIndex).toBe(0)
        expect(fn.blocks[0].instructions[0].line).toBe(12)

        rawPayload[0] = 0x01
        val moduleA = DynamoModule(
            name = "cached_mod",
            functions = listOf(fn),
            precompiledArtifactPool = listOf(artA)
        )
        val moduleB = moduleA.copy(precompiledArtifactPool = listOf(artB))
        val moduleDiff = moduleA.copy(precompiledArtifactPool = listOf(artDiff))
        expect(moduleA).toEqual(moduleB)
        expect(moduleA.hashCode()).toBe(moduleB.hashCode())
        expect(moduleA).not.toEqual(moduleDiff)
        verifier.verifyModule(moduleA)

        val cacheEntry = DynamoFileIrCacheEntry(
            canonicalPath = "/src/app/home.src",
            contentHash = "sha256:abcd1234",
            mtimeMs = 1700000000000L,
            byteLength = 4096L,
            stage1IrModule = moduleA,
            declaredSymbols = setOf("load_artifact_fn"),
            dependencyPaths = setOf("/src/app/shared.src")
        )
        expect(cacheEntry.canonicalPath).toBe("/src/app/home.src")
        expect(cacheEntry.contentHash).toBe("sha256:abcd1234")
        expect(cacheEntry.byteLength).toBe(4096L)
        expect(cacheEntry.stage1IrModule).toEqual(moduleA)
        expect(cacheEntry.declaredSymbols).toEqual(setOf("load_artifact_fn"))
        expect(cacheEntry.dependencyPaths).toEqual(setOf("/src/app/shared.src"))

        val badArtifactIdx = DynamoFunctionDecl(
            id = "badArtifactIdx",
            name = "badArtifactIdx",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        expect { verifier.verify(badArtifactIdx) }.toThrow(DynamoIrVerificationException::class)

        val badArtifactDst = DynamoFunctionDecl(
            id = "badArtifactDst",
            name = "badArtifactDst",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = -1, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            constantPool = poolA,
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        expect { verifier.verify(badArtifactDst) }.toThrow(DynamoIrVerificationException::class)
    }
}
