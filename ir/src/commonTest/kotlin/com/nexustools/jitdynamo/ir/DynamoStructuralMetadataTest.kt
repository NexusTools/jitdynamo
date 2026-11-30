package com.nexustools.jitdynamo.ir

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DynamoStructuralMetadataTest {
    private val verifier = DynamoIrVerifier()

    private fun simpleVoidFn(id: String, nested: List<DynamoFunctionDecl> = emptyList()): DynamoFunctionDecl =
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

    @Test
    fun namespaceAndModuleCollectAllFunctionsAcrossNestedClassesAndNamespaces() {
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

        assertEquals(
            listOf("ns_root_fn", "ns_root_cls_method", "ns_leaf_fn", "ns_leaf_fn_inner", "ns_leaf_enum_m"),
            nsRoot.allFunctions().map { it.id }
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

        assertEquals(
            listOf(
                "outer_cls_method",
                "nested_cls_ctor",
                "nested_cls_method",
                "ns_root_fn",
                "ns_root_cls_method",
                "ns_leaf_fn",
                "ns_leaf_fn_inner",
                "ns_leaf_enum_m"
            ),
            module.allFunctions().map { it.id }
        )
        verifier.verifyModule(module)
    }

    @Test
    fun metadataModelsAndExtendedDeclDefaultsWork() {
        val exportDefault = DynamoExportDecl("default", "MyClass", DynamoExportKind.CLASS, isDefault = true)
        assertEquals(DynamoExportKind.CLASS, exportDefault.kind)
        assertTrue(exportDefault.isDefault)

        val reExport = DynamoReExportDecl("./mod", exportedName = "foo", localName = "bar", isWildcard = false)
        assertEquals("./mod", reExport.fromModule)
        assertEquals("foo", reExport.exportedName)
        assertEquals("bar", reExport.localName)
        assertFalse(reExport.isWildcard)

        val reflNoNs = DynamoReflectionMetadata(originalName = "User")
        assertEquals("User", reflNoNs.canonicalName)
        assertEquals("User", reflNoNs.originalQualifiedName)

        val reflWithNs = DynamoReflectionMetadata(
            originalName = "User",
            canonicalName = "App_Model_User",
            originalNamespace = "App\\Model",
            docComment = "User entity",
            sourceLanguage = "php",
            attributes = mapOf("table" to "users")
        )
        assertEquals("App\\Model.User", reflWithNs.originalQualifiedName)
        assertEquals("users", reflWithNs.attributes["table"])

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
        assertTrue(effects.isPure)
        assertFalse(effects.mayMutateGlobals)

        val regex = DynamoRegexDescriptor(
            pattern = "(?<id>\\d+)",
            flags = "u",
            dialect = DynamoRegexDialect.PCRE,
            delimiter = '#',
            namedGroups = mapOf("id" to 1)
        )
        assertEquals(DynamoRegexDialect.PCRE, regex.dialect)
        assertEquals('#', regex.delimiter)
        assertEquals(1, regex.namedGroups["id"])

        val fmt = DynamoFormatTemplateDescriptor(
            kind = DynamoFormatTemplateKind.PACK,
            rawPattern = "N2a4",
            segments = listOf("N2", "a4")
        )
        assertEquals(DynamoFormatTemplateKind.PACK, fmt.kind)
        assertEquals(2, fmt.segments.size)

        val frame = DynamoStackFrameDescriptor(
            canonicalId = "App_User_getName",
            originalClassName = "User",
            originalFunctionName = "getName",
            originalNamespace = "App",
            sourceFile = "User.php",
            isStatic = false,
            callKind = "method"
        )
        assertEquals("User", frame.originalClassName)
        assertEquals("method", frame.callKind)

        val param = DynamoParamDecl("limit", DynamoType.I32, defaultValue = 10, hasDefaultValue = true)
        assertTrue(param.hasDefaultValue)
        assertEquals(10, param.defaultValue)

        val field = DynamoFieldDecl("nickname", DynamoType.Str, isOptional = true, reflection = reflNoNs, docComment = "Nick")
        assertTrue(field.isOptional)
        assertEquals("Nick", field.docComment)

        val iface = DynamoInterfaceDecl(
            name = "Repository",
            visibility = DynamoVisibility.INTERNAL,
            isExported = false,
            typeParameters = listOf("T"),
            properties = listOf(field),
            reflection = reflWithNs,
            docComment = "Repo"
        )
        assertEquals(listOf("T"), iface.typeParameters)
        assertEquals(1, iface.properties.size)
        assertFalse(iface.isExported)

        val enumDecl = DynamoEnumDecl(
            name = "Status",
            visibility = DynamoVisibility.PROTECTED,
            isExported = false,
            reflection = reflNoNs,
            docComment = "Status enum"
        )
        assertEquals(DynamoVisibility.PROTECTED, enumDecl.visibility)
        assertEquals("Status enum", enumDecl.docComment)
    }

    @Test
    fun newDynamoTypesAndRegisterClassMappings() {
        val primitives = listOf(DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.F32)
        assertTrue(DynamoType.I8.isPrimitiveNumeric())
        assertTrue(DynamoType.U8.isPrimitiveNumeric())
        assertTrue(DynamoType.I16.isPrimitiveNumeric())
        assertTrue(DynamoType.F32.isPrimitiveNumeric())

        assertTrue(DynamoType.I8.isIntegerLike())
        assertTrue(DynamoType.U8.isIntegerLike())
        assertTrue(DynamoType.I16.isIntegerLike())
        assertFalse(DynamoType.F32.isIntegerLike())
        assertTrue(DynamoType.F32.isFloatingPoint())

        assertEquals(DynamoRegisterClass.INT_GPR, DynamoRegisterClass.fromType(DynamoType.I8))
        assertEquals(DynamoRegisterClass.INT_GPR, DynamoRegisterClass.fromType(DynamoType.U8))
        assertEquals(DynamoRegisterClass.INT_GPR, DynamoRegisterClass.fromType(DynamoType.I16))
        assertEquals(DynamoRegisterClass.FP_REG, DynamoRegisterClass.fromType(DynamoType.F32))

        val generic = DynamoType.GenericRef("List", listOf(DynamoType.I32))
        val union = DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str))
        val map = DynamoType.MapOf(DynamoType.Str, generic)
        val tuple = DynamoType.Tuple(primitives)
        val typeVar = DynamoType.TypeVar("T", listOf(DynamoType.Ref("Comparable")))

        for (t in listOf(generic, union, map, tuple, typeVar)) {
            assertFalse(t.isPrimitiveNumeric())
            assertFalse(t.isIntegerLike())
            assertFalse(t.isFloatingPoint())
            assertEquals(DynamoRegisterClass.OBJ_REF, DynamoRegisterClass.fromType(t))
        }
    }

    @Test
    fun constantPoolAndFunctionDeclEqualityIncludeAllPoolsAndMetadata() {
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

        assertEquals(poolA, poolB)
        assertEquals(poolA.hashCode(), poolB.hashCode())
        assertNotEquals(poolA, poolDiffBlob)
        assertNotEquals(poolA, DynamoConstantPool.EMPTY)

        val fnA = simpleVoidFn("eq_fn").copy(
            constantPool = poolA,
            visibility = DynamoVisibility.INTERNAL,
            isExported = false,
            typeParameters = listOf("T"),
            effects = DynamoFunctionEffects(isPure = true, isNoThrow = true)
        )
        val fnB = fnA.copy(constantPool = poolB)
        assertEquals(fnA, fnB)
        assertEquals(fnA.hashCode(), fnB.hashCode())

        assertNotEquals(fnA, fnA.copy(constantPool = poolDiffBlob))
        assertNotEquals(fnA, fnA.copy(visibility = DynamoVisibility.PUBLIC))
        assertNotEquals(fnA, fnA.copy(isExported = true))
        assertNotEquals(fnA, fnA.copy(typeParameters = listOf("U")))
        assertNotEquals(fnA, fnA.copy(effects = DynamoFunctionEffects()))
    }

    @Test
    fun builderInternsNewConstantsEmitsNewInstructionsAndAttachesMetadata() {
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
        // Mutating caller buffer must not alter pooled bytes or prevent matching another identical array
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

        assertEquals(1, fn.constantPool.byteBlobs.size)
        assertTrue(byteArrayOf(0x41, 0x42, 0x43).contentEquals(fn.constantPool.byteBlobs[0]))
        assertEquals(1, fn.constantPool.regexDescriptors.size)
        assertEquals(1, fn.constantPool.formatTemplates.size)

        assertEquals(DynamoVisibility.PROTECTED, fn.visibility)
        assertFalse(fn.isExported)
        assertEquals(listOf("K"), fn.typeParameters)
        assertEquals(effects, fn.effects)
        assertEquals(refl, fn.reflection)
        assertEquals(frame, fn.frameDescriptor)
        assertEquals(listOf(ann), fn.annotations)
        assertEquals("Builds thing", fn.docComment)

        assertTrue(DynamoOpcode.CONST_BYTES.isPure())
        assertTrue(DynamoOpcode.LOAD_PRECOMPILED_REGEX.isPure())
        assertTrue(DynamoOpcode.LOAD_FORMAT_TEMPLATE.isPure())
        assertTrue(DynamoOpcode.STR_CONCAT_N.isPure())
        assertTrue(DynamoOpcode.GUARD_TYPE.isTerminator())
        assertEquals(listOf(pass, fail), guardInstr.successorBlocks())

        val liveIn = DynamoLivenessAnalyzer().computeBlockLiveIn(fn)
        assertTrue(rFmt1 in liveIn[pass])
        assertTrue(rIn in liveIn[pass])
    }

    @Test
    fun verifierRejectsInvalidNewInstructionOperands() {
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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badBytesIdx) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badRegexIdx) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badFmtIdx) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badConcatDst) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badConcatArg) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badGuardMissingSrc) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badGuardPassBlock) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badGuardFailBlock) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badGuardMissingType) }
    }

    @Test
    fun precompiledArtifactDescriptorCacheEntryAndLoadPrecompiledObjectWork() {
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

        assertEquals(artA, artB)
        assertEquals(artA.hashCode(), artB.hashCode())
        assertNotEquals(artA, artDiff)

        val poolA = DynamoConstantPool(precompiledArtifacts = arrayOf(artA))
        val poolB = DynamoConstantPool(precompiledArtifacts = arrayOf(artB))
        val poolDiff = DynamoConstantPool(precompiledArtifacts = arrayOf(artDiff))
        assertEquals(poolA, poolB)
        assertEquals(poolA.hashCode(), poolB.hashCode())
        assertNotEquals(poolA, poolDiff)

        assertTrue(DynamoOpcode.LOAD_PRECOMPILED_OBJECT.isPure())

        val builder = DynamoIrBuilder("load_artifact_fn", returnType = DynamoType.Dynamic)
        val rObj1 = builder.allocReg(DynamoType.Dynamic)
        val rObj2 = builder.allocReg(DynamoType.Dynamic)
        val idx1 = builder.loadPrecompiledObject(rObj1, artA, line = 12)
        val rawBeforeMut = rawPayload.copyOf()
        rawPayload[0] = 0x7E
        val idx2 = builder.loadPrecompiledObject(rObj2, artB, line = 13)
        val idx3 = builder.addPrecompiledArtifact(artDiff)
        builder.ret(rObj1, line = 14)

        assertEquals(0, idx1)
        assertEquals(0, idx2)
        assertEquals(1, idx3)

        val fn = builder.build()
        verifier.verify(fn)
        assertEquals(2, fn.constantPool.precompiledArtifacts.size)
        assertTrue(rawBeforeMut.contentEquals(fn.constantPool.precompiledArtifacts[0].binaryPayload))
        assertEquals(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, fn.blocks[0].instructions[0].opcode)
        assertEquals(0, fn.blocks[0].instructions[0].constIndex)
        assertEquals(12, fn.blocks[0].instructions[0].line)

        rawPayload[0] = 0x01
        val moduleA = DynamoModule(
            name = "cached_mod",
            functions = listOf(fn),
            precompiledArtifactPool = listOf(artA)
        )
        val moduleB = moduleA.copy(precompiledArtifactPool = listOf(artB))
        val moduleDiff = moduleA.copy(precompiledArtifactPool = listOf(artDiff))
        assertEquals(moduleA, moduleB)
        assertEquals(moduleA.hashCode(), moduleB.hashCode())
        assertNotEquals(moduleA, moduleDiff)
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
        assertEquals("/src/app/home.src", cacheEntry.canonicalPath)
        assertEquals("sha256:abcd1234", cacheEntry.contentHash)
        assertEquals(4096L, cacheEntry.byteLength)
        assertEquals(moduleA, cacheEntry.stage1IrModule)
        assertEquals(setOf("load_artifact_fn"), cacheEntry.declaredSymbols)
        assertEquals(setOf("/src/app/shared.src"), cacheEntry.dependencyPaths)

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badArtifactIdx) }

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
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badArtifactDst) }
    }
}
