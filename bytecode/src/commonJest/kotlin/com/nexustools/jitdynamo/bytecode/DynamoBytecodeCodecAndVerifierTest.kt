package com.nexustools.jitdynamo.bytecode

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
import com.nexustools.jitdynamo.ir.DynamoIrVerificationException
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
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private fun buildRichRoundTripModule(
    sourceFile: String,
    baseLine: Int,
    reverseMapOrder: Boolean = false
): DynamoModule {
    val all21Types = listOf(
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
        DynamoType.Ref("com.example.CustomRef"),
        DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str, DynamoType.Nullable(DynamoType.I32))),
        DynamoType.Union(listOf(DynamoType.I32, DynamoType.Str)),
        DynamoType.ArrayOf(DynamoType.F64),
        DynamoType.MapOf(DynamoType.Str, DynamoType.ByRef(DynamoType.I64)),
        DynamoType.Tuple(listOf(DynamoType.I8, DynamoType.Bool, DynamoType.F32)),
        DynamoType.Nullable(DynamoType.I64),
        DynamoType.ByRef(DynamoType.U8),
        DynamoType.TypeVar("T", listOf(DynamoType.Ref("java.lang.Comparable"))),
        DynamoType.FunctionType(listOf(DynamoType.I32, DynamoType.Str), DynamoType.Bool, isAsync = true)
    )

    val nestedClosure = DynamoIrBuilder(
        id = "nested_closure",
        name = "nestedClosure",
        params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
        returnType = DynamoType.I64,
        captureNames = listOf("outerVal"),
        captureIsByRef = booleanArrayOf(true),
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 1, 1, baseLine + 5, 1)
    ).apply {
        val rEnv = allocReg(DynamoType.I64)
        val rDelta = allocReg(DynamoType.I64)
        val rSum = allocReg(DynamoType.I64)
        loadParam(rDelta, 0, line = baseLine + 2)
        loadEnv(rEnv, "outerVal", line = baseLine + 3)
        addI64(rSum, rEnv, rDelta, line = baseLine + 4)
        ret(rSum, line = baseLine + 5)
    }.build()

    val richFn = DynamoIrBuilder(
        id = "rich_fn",
        name = "richFn",
        params = listOf(
            DynamoParamDecl(
                name = "x",
                type = DynamoType.I32,
                defaultValueFunctionId = "def_x",
                isVariadic = false,
                isByRef = true,
                annotations = listOf(DynamoAnnotation("com.example.PAnn", mapOf("k" to 7.toShort()))),
                defaultValue = 11,
                hasDefaultValue = true
            )
        ),
        returnType = DynamoType.Dynamic,
        isAsync = true,
        isGenerator = false,
        captureNames = listOf("cap"),
        captureIsByRef = booleanArrayOf(false),
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 10, 2, baseLine + 30, 2)
    ).apply {
        effects = DynamoFunctionEffects(
            isPure = false,
            isReadOnly = false,
            isNoThrow = false,
            isNoAlloc = false,
            isLeaf = false,
            isTailRecursive = false,
            isInlineCandidate = true,
            isNeverInline = false,
            mayMutateGlobals = true,
            mayEscapeArgs = true
        )
        reflection = DynamoReflectionMetadata("richFn", "rich_fn", "pkg", "pkg.richFn", "doc", "ts", mapOf("tier" to "1"))
        frameDescriptor = DynamoStackFrameDescriptor("rich_fn", "Widget", "richFn", "pkg", sourceFile, isStatic = true, callKind = "method")
        annotations = listOf(DynamoAnnotation("com.example.FnAnn", mapOf("v" to 2.5)))
        docComment = "Rich function doc"
        addNestedFunction(nestedClosure)

        val bEntry = createBlock("entry")
        val bCase1 = createBlock("case1")
        val bTry = createBlock("tryBlock")
        val bCatch = createBlock("catchBlock")
        val bFinally = createBlock("finallyBlock")
        val bExit = createBlock("exit")

        val rX = allocReg(DynamoType.I32)
        val rOff0 = allocReg(DynamoType.I32)
        val rLen4 = allocReg(DynamoType.I32)
        val rRespOff = allocReg(DynamoType.I32)
        val rRespCap = allocReg(DynamoType.I32)
        val rReply = allocReg(DynamoType.I32)
        val rNamed = allocReg(DynamoType.Dynamic)
        val rBytes = allocReg(DynamoType.ArrayOf(DynamoType.I8))
        val rRx = allocReg(DynamoType.Dynamic)
        val rFmt = allocReg(DynamoType.Dynamic)
        val rArt = allocReg(DynamoType.Dynamic)
        val rNegZero = allocReg(DynamoType.F64)
        val rCaught = allocReg(DynamoType.Dynamic)
        val rOut = allocReg(DynamoType.Dynamic)
        for (t in all21Types) {
            allocReg(t)
        }

        switchToBlock(bEntry)
        loadParam(rX, 0, line = baseLine + 11)
        constNull(rOut, line = baseLine + 11)
        constI32(rOff0, 0, line = baseLine + 12)
        constI32(rLen4, 4, line = baseLine + 12)
        constI32(rRespOff, 8, line = baseLine + 12)
        constI32(rRespCap, 16, line = baseLine + 12)
        constBytes(rBytes, byteArrayOf(1, 2, 3, 4), line = baseLine + 13)
        loadPrecompiledRegex(
            rRx,
            DynamoRegexDescriptor("[a-z]+", "gi", DynamoRegexDialect.PCRE, '#', mapOf("word" to 1)),
            line = baseLine + 14
        )
        loadFormatTemplate(
            rFmt,
            DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s=%d", listOf("%s", "=", "%d")),
            line = baseLine + 15
        )
        loadPrecompiledObject(
            rArt,
            DynamoPrecompiledArtifactDescriptor("lut", "k1", mapOf("a" to 1L, "b" to listOf(9, 8)), byteArrayOf(7, 6)),
            line = baseLine + 16
        )
        constF64(rNegZero, -0.0, line = baseLine + 17)
        switchTable(rX, longArrayOf(1L, 2L), intArrayOf(bCase1, bTry), bTry, line = baseLine + 18)

        switchToBlock(bCase1)
        hostSyscall(rNamed, "cap::audit::log", intArrayOf(rX), capId = 4, opId = 9, line = baseLine + 19)
        move(rOut, rNamed, line = baseLine + 20)
        jump(bExit, line = baseLine + 20)

        addTryRegion(bTry, bTry, bCatch, finallyBlock = bFinally, catchReg = rCaught, catchTypeFqn = "DynamoException")
        switchToBlock(bTry)
        hostSyscallArena(rReply, "cap::ipc::echo", 2, 5, rOff0, rLen4, rRespOff, rRespCap, line = baseLine + 21)
        move(rOut, rReply, line = baseLine + 22)
        jump(bFinally, line = baseLine + 22)

        switchToBlock(bCatch)
        catchException(rOut, line = baseLine + 23)
        jump(bFinally, line = baseLine + 24)

        switchToBlock(bFinally)
        jump(bExit, line = baseLine + 25)

        switchToBlock(bExit)
        ret(rOut, line = baseLine + 26)
    }.build()

    val topInit = DynamoIrBuilder(id = "top_init", name = "topInit", returnType = DynamoType.Void).apply {
        retVoid(line = baseLine + 1)
    }.build()

    val rxPool = listOf(DynamoRegexDescriptor("^[0-9]+$", "m", DynamoRegexDialect.ECMASCRIPT, '/', mapOf("num" to 1)))
    val ftPool = listOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.PACK, "N*", listOf("N*")))
    val blobs = listOf(byteArrayOf(0x10, 0x20, 0x30))
    val artPool = listOf(DynamoPrecompiledArtifactDescriptor("tbl", "main", mapOf("c" to true), byteArrayOf(42)))

    val constantsMap: Map<String, Any?> = if (reverseMapOrder) {
        linkedMapOf("z" to 99L, "m" to listOf("a", 2), "a" to mapOf("nested" to 3.25))
    } else {
        linkedMapOf("a" to mapOf("nested" to 3.25), "m" to listOf("a", 2), "z" to 99L)
    }
    val metaMap: Map<String, String> = if (reverseMapOrder) {
        linkedMapOf("k2" to "v2", "k1" to "v1")
    } else {
        linkedMapOf("k1" to "v1", "k2" to "v2")
    }

    val iface = DynamoInterfaceDecl(
        name = "Service",
        packageName = "com.example",
        superInterfaces = listOf("java.io.Closeable"),
        methods = listOf(DynamoMethodDecl("run", DynamoVisibility.PUBLIC, setOf(DynamoModifier.ABSTRACT), richFn)),
        constants = mapOf("IFACE_VER" to 1),
        annotations = listOf(DynamoAnnotation("com.example.IfaceAnn")),
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 40, 1, baseLine + 45, 1),
        visibility = DynamoVisibility.PUBLIC,
        isExported = true,
        typeParameters = listOf("E"),
        properties = listOf(DynamoFieldDecl("prop", DynamoType.Str, isOptional = true)),
        reflection = DynamoReflectionMetadata("Service"),
        docComment = "Service interface"
    )

    val nestedCls = DynamoClassDecl(
        name = "Inner",
        packageName = "com.example",
        modifiers = setOf(DynamoModifier.FINAL),
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 50, 2, baseLine + 52, 2)
    )

    val cls = DynamoClassDecl(
        name = "Widget",
        packageName = "com.example",
        superClass = "java.lang.Object",
        interfaces = listOf("com.example.Service"),
        modifiers = setOf(DynamoModifier.OPEN, DynamoModifier.FINAL),
        typeParameters = listOf("T"),
        fields = listOf(
            DynamoFieldDecl(
                name = "count",
                type = DynamoType.I32,
                visibility = DynamoVisibility.PRIVATE,
                modifiers = setOf(DynamoModifier.READONLY),
                initialValue = 0,
                hasExplicitInitializer = true,
                getterFunctionId = "getCount",
                setterFunctionId = "setCount",
                annotations = listOf(DynamoAnnotation("com.example.FieldAnn")),
                isOptional = false,
                reflection = DynamoReflectionMetadata("count"),
                docComment = "Count field"
            )
        ),
        staticFields = listOf(DynamoFieldDecl("TAG", DynamoType.Str, initialValue = "W", hasExplicitInitializer = true)),
        constructors = listOf(DynamoConstructorDecl(DynamoVisibility.PUBLIC, richFn, superArgCount = 0)),
        methods = listOf(DynamoMethodDecl("compute", DynamoVisibility.PUBLIC, setOf(DynamoModifier.OVERRIDE), richFn)),
        staticMethods = listOf(DynamoMethodDecl("create", DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), richFn)),
        constants = mapOf("MAX" to 100L),
        annotations = listOf(DynamoAnnotation("com.example.ClassAnn")),
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 46, 1, baseLine + 60, 1),
        visibility = DynamoVisibility.PUBLIC,
        isExported = true,
        traits = listOf("Loggable"),
        nestedClasses = listOf(nestedCls),
        reflection = DynamoReflectionMetadata("Widget"),
        docComment = "Widget class"
    )

    val en = DynamoEnumDecl(
        name = "Color",
        packageName = "com.example",
        backingType = DynamoType.Str,
        interfaces = listOf("java.io.Serializable"),
        entries = listOf(DynamoEnumEntryDecl("RED", "red"), DynamoEnumEntryDecl("BLUE", "blue")),
        methods = listOf(DynamoMethodDecl("label", DynamoVisibility.PUBLIC, function = richFn)),
        staticMethods = listOf(DynamoMethodDecl("fromCode", DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), function = richFn)),
        constants = mapOf("DEFAULT" to "red"),
        annotations = listOf(DynamoAnnotation("com.example.EnumAnn")),
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 61, 1, baseLine + 65, 1),
        visibility = DynamoVisibility.INTERNAL,
        isExported = false,
        reflection = DynamoReflectionMetadata("Color"),
        docComment = "Color enum"
    )

    val ns = DynamoNamespaceDecl(
        name = "util",
        canonicalName = "com.example.util",
        originalName = "util",
        namespaces = listOf(
            DynamoNamespaceDecl(
                name = "sub",
                functions = listOf(richFn),
                sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 70, 1, baseLine + 72, 1)
            )
        ),
        classes = listOf(nestedCls),
        interfaces = listOf(iface),
        enums = listOf(en),
        functions = listOf(richFn),
        constants = mapOf("NS_CONST" to 42),
        properties = listOf(DynamoFieldDecl("nsProp", DynamoType.Bool)),
        exports = listOf(DynamoExportDecl("utilFn", "rich_fn", DynamoExportKind.FUNCTION, isDefault = false)),
        reExports = listOf(DynamoReExportDecl("./other", "foo", "bar", isWildcard = false)),
        docComment = "Util namespace",
        sourceSpan = DynamoSourceSpan(sourceFile, baseLine + 66, 1, baseLine + 75, 1)
    )

    return DynamoModule(
        name = "RichBytecodeModule",
        packageName = "com.example",
        sourceFile = sourceFile,
        classes = listOf(cls),
        interfaces = listOf(iface),
        enums = listOf(en),
        functions = listOf(richFn),
        topLevelInit = topInit,
        constants = constantsMap,
        exports = listOf("rich_fn", "Widget"),
        metadata = metaMap,
        namespaces = listOf(ns),
        exportDecls = listOf(DynamoExportDecl("default", "rich_fn", DynamoExportKind.FUNCTION, isDefault = true)),
        reExports = listOf(DynamoReExportDecl("mod:other", isWildcard = true)),
        sourceLanguage = "typescript",
        moduleFormat = "esm",
        reflectionMetadata = DynamoReflectionMetadata("RichBytecodeModule", sourceLanguage = "typescript"),
        defaultHooksFactoryFqn = "com.example.HooksFactory",
        compiledRegexPool = rxPool,
        formatTemplatePool = ftPool,
        byteBlobs = blobs,
        precompiledArtifactPool = artPool
    )
}

@JestSuite
val dynamoBytecodeCodecAndVerifierSuite = jestSuite("DynamoBytecodeCodecAndVerifierTest") {
    val verifier = DynamoBytecodeVerifier()

    it("opcodeWireTableIsBijectiveAcrossAllOpcodesAndPinnedValuesAreDecoupledFromOrdinal") {
        val entries = DynamoOpcodeWireTable.allEntries
        expect(entries.size).toBe(DynamoOpcode.entries.size)
        val seenWireCodes = HashSet<Int>(entries.size * 2)
        val seenOpcodes = HashSet<DynamoOpcode>(entries.size * 2)
        for (entry in entries) {
            expect(entry.wireCode in 0..0xFFFF).toBe(true)
            expect(seenWireCodes.add(entry.wireCode)).toBe(true)
            expect(seenOpcodes.add(entry.opcode)).toBe(true)
            expect(DynamoOpcodeWireTable.entryFor(entry.opcode)).toEqual(entry)
            expect(DynamoOpcodeWireTable.entryForWireCode(entry.wireCode)).toEqual(entry)
        }
        expect(seenOpcodes.size).toBe(DynamoOpcode.entries.size)

        // Spot-check pinned wire codes and decoupling from enum ordinal
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.NOP)).toBe(0x0000)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.ADD_I64)).toBe(0x0020)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.RETURN)).toBe(0x0085)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.HOST_SYSCALL)).toBe(0x00E0)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.HOST_SYSCALL) != DynamoOpcode.HOST_SYSCALL.ordinal).toBe(true)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.RETURN) != DynamoOpcode.RETURN.ordinal).toBe(true)
    }

    it("roundTripsComplexModuleAndFunctionPreservesDeterminismAndStripsDebugInfo") {
        val modA = buildRichRoundTripModule(sourceFile = "/workspace/a/Rich.ts", baseLine = 10, reverseMapOrder = false)
        val modB = buildRichRoundTripModule(sourceFile = "/other/path/Rich.ts", baseLine = 500, reverseMapOrder = true)

        val encodedWithDebug = DynamoBytecodeWriter.writeModule(modA, DynamoBytecodeOptions(includeDebugInfo = true))
        val decodedWithDebug = DynamoBytecodeReader.readModule(encodedWithDebug)
        expect(decodedWithDebug).toEqual(modA)
        verifier.verifyBytes(encodedWithDebug)

        // Re-encoding decoded module produces identical bytes
        val reEncoded = DynamoBytecodeWriter.writeModule(decodedWithDebug, DynamoBytecodeOptions(includeDebugInfo = true))
        expect(reEncoded.contentEquals(encodedWithDebug)).toBe(true)

        // Debug-info stripping produces identical bytes across differing paths, line numbers, and map insertion orders
        val strippedA = DynamoBytecodeWriter.writeModule(modA, DynamoBytecodeOptions(includeDebugInfo = false))
        val strippedB = DynamoBytecodeWriter.writeModule(modB, DynamoBytecodeOptions(includeDebugInfo = false))
        expect(strippedA.contentEquals(strippedB)).toBe(true)
        expect(strippedA.size < encodedWithDebug.size).toBe(true)

        val decodedStripped = DynamoBytecodeReader.readModule(strippedA)
        expect(decodedStripped.sourceFile).toBe("<unknown>")
        expect(decodedStripped.functions[0].sourceSpan).toBeNull()
        expect(decodedStripped.functions[0].frameDescriptor).toBeNull()
        expect(decodedStripped.functions[0].blocks.all { b -> b.instructions.all { it.line == -1 } }).toBe(true)
        expect(decodedStripped.classes[0].sourceSpan).toBeNull()
        expect(decodedStripped.interfaces[0].sourceSpan).toBeNull()
        expect(decodedStripped.enums[0].sourceSpan).toBeNull()
        expect(decodedStripped.namespaces[0].sourceSpan).toBeNull()

        // Single-function encode/decode round-trip
        val fn = modA.functions[0]
        val fnBytes = DynamoBytecodeWriter.writeFunction(fn, DynamoBytecodeOptions(includeDebugInfo = true))
        expect(DynamoBytecodeReader.readFunction(fnBytes)).toEqual(fn)
        expect { DynamoBytecodeReader.readModule(fnBytes) }.toThrow(DynamoBytecodeException::class)
        expect { DynamoBytecodeReader.readFunction(encodedWithDebug) }.toThrow(DynamoBytecodeException::class)
    }

    it("rejectsMalformedTruncatedAndLimitExceedingBytecodeWithDynamoBytecodeException") {
        val validMod = buildRichRoundTripModule("Fuzz.ts", 1)
        val validBytes = DynamoBytecodeWriter.writeModule(validMod)

        // Truncated prefixes
        val cutPoints = listOf(0, 1, 4, 10, 15, 16, 17, 21, validBytes.size / 2, validBytes.size - 1)
        for (cut in cutPoints) {
            expect { DynamoBytecodeReader.readModule(validBytes.copyOf(cut)) }.toThrow(DynamoBytecodeException::class)
        }

        // Bad magic
        val badMagic = validBytes.copyOf()
        badMagic[0] = 'X'.code.toByte()
        expect { DynamoBytecodeReader.readModule(badMagic) }.toThrow(DynamoBytecodeException::class)

        // Unsupported version
        val badMajor = validBytes.copyOf()
        badMajor[4] = 2
        expect { DynamoBytecodeReader.readModule(badMajor) }.toThrow(DynamoBytecodeException::class)

        val badMinor = validBytes.copyOf()
        badMinor[6] = 1
        expect { DynamoBytecodeReader.readModule(badMinor) }.toThrow(DynamoBytecodeException::class)

        // Trailing garbage byte
        val trailing = validBytes + byteArrayOf(0x7F)
        expect { DynamoBytecodeReader.readModule(trailing) }.toThrow(DynamoBytecodeException::class)

        // Pre-materialization limits enforcement
        expect {
            DynamoBytecodeReader.readModule(validBytes, DynamoBytecodeLimits(maxBytes = validBytes.size - 1))
        }.toThrow(DynamoBytecodeException::class)
        expect {
            DynamoBytecodeReader.readModule(validBytes, DynamoBytecodeLimits(maxTypeNestingDepth = 1))
        }.toThrow(DynamoBytecodeException::class)
        expect {
            DynamoBytecodeReader.readModule(validBytes, DynamoBytecodeLimits(maxRegisters = 2))
        }.toThrow(DynamoBytecodeException::class)
        expect {
            DynamoBytecodeReader.readModule(validBytes, DynamoBytecodeLimits(maxFunctions = 1))
        }.toThrow(DynamoBytecodeException::class)

        // Malformed oversized count in header/section without OOM
        val fakeHugeStrings = byteArrayOf(
            0x44, 0x59, 0x4E, 0x42, // magic
            0x01, 0x00, 0x00, 0x00, // v1.0
            0x00, 0x00, 0x00, 0x00, // flags
            0x01, 0x00, 0x00, 0x00, // 1 section
            0x01, // STRINGS
            0x05, 0x00, 0x00, 0x00, // len = 5
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07 // huge varint count
        )
        expect { DynamoBytecodeReader.readModule(fakeHugeStrings) }.toThrow(DynamoBytecodeException::class)

        // Invalid wire opcode in single-function stream
        val simpleFn = DynamoIrBuilder("simple", returnType = DynamoType.Void).apply {
            nop()
            retVoid()
        }.build()
        val simpleBytes = DynamoBytecodeWriter.writeFunction(simpleFn, DynamoBytecodeOptions(includeDebugInfo = false))
        // Corrupt last instruction's opcode (RETURN_VOID = 0x86, 0x00 -> 0xFE, 0xFF)
        val badOpcodeBytes = simpleBytes.copyOf()
        badOpcodeBytes[badOpcodeBytes.size - 3] = 0xFE.toByte()
        badOpcodeBytes[badOpcodeBytes.size - 2] = 0xFF.toByte()
        expect { DynamoBytecodeReader.readFunction(badOpcodeBytes) }.toThrow(DynamoBytecodeException::class)
    }

    it("enforcesProfilesDefiniteAssignmentTypeCompatibilityAndDeclaredImports") {
        // 1. Profile checks: PURE_NUMERIC vs SANDBOXED_PLUGIN vs FULL_DYNAMIC
        val numericFn = DynamoIrBuilder(
            id = "num_fn",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rSum = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            loadParam(rN, 0)
            constI32(rOne, 1)
            addI32(rSum, rN, rOne)
            cmpI32(rCond, rSum, rOne, DynamoCmpPredicate.GT)
            selectI32(rSum, rSum, rOne, rCond)
            ret(rSum)
        }.build()
        verifier.verifyModule(DynamoModule("num_mod", functions = listOf(numericFn)), profile = DynamoIrProfile.PURE_NUMERIC)

        val syscallFn = DynamoIrBuilder(id = "sys_fn", returnType = DynamoType.Dynamic).apply {
            val rOut = allocReg(DynamoType.Dynamic)
            hostSyscall(rOut, "cap::clock::now")
            ret(rOut)
        }.build()
        val syscallMod = DynamoModule("sys_mod", functions = listOf(syscallFn))
        expect {
            verifier.verifyModule(syscallMod, profile = DynamoIrProfile.PURE_NUMERIC)
        }.toThrow(DynamoIrVerificationException::class)
        verifier.verifyModule(syscallMod, profile = DynamoIrProfile.SANDBOXED_PLUGIN)

        val staticFn = DynamoIrBuilder(id = "stat_fn", returnType = DynamoType.Dynamic).apply {
            val rOut = allocReg(DynamoType.Dynamic)
            getStatic(rOut, "java.lang.System.out")
            ret(rOut)
        }.build()
        val staticMod = DynamoModule("stat_mod", functions = listOf(staticFn))
        expect {
            verifier.verifyModule(staticMod, profile = DynamoIrProfile.SANDBOXED_PLUGIN)
        }.toThrow(DynamoIrVerificationException::class)
        verifier.verifyModule(staticMod, profile = DynamoIrProfile.FULL_DYNAMIC)

        // 2. Definite assignment checks
        val uninitDiamond = DynamoIrBuilder(
            id = "uninit_diamond",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool)),
            returnType = DynamoType.I32
        ).apply {
            val b0 = createBlock("entry")
            val bThen = createBlock("then")
            val bElse = createBlock("else")
            val bJoin = createBlock("join")
            val rFlag = allocReg(DynamoType.Bool)
            val rVal = allocReg(DynamoType.I32)

            switchToBlock(b0)
            loadParam(rFlag, 0)
            branchIfTrue(rFlag, bThen, bElse)

            switchToBlock(bThen)
            constI32(rVal, 10)
            jump(bJoin)

            switchToBlock(bElse)
            // Missing assignment to rVal on else path!
            jump(bJoin)

            switchToBlock(bJoin)
            ret(rVal)
        }.build()
        expect {
            verifier.verifyModule(DynamoModule("bad_def", functions = listOf(uninitDiamond)))
        }.toThrow(DynamoIrVerificationException::class)

        // Try-catch definite assignment: reading catchReg is valid, reading try-only reg in catch fails
        val badCatchRead = DynamoIrBuilder(id = "bad_catch", returnType = DynamoType.Dynamic).apply {
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")
            val rTryOnly = allocReg(DynamoType.I32)
            val rCatch = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bTry, bCatch, catchReg = rCatch)

            switchToBlock(bTry)
            constI32(rTryOnly, 7)
            hostSyscall(rCatch, "cap::fail")
            ret(rTryOnly)

            switchToBlock(bCatch)
            ret(rTryOnly)
        }.build()
        expect {
            verifier.verifyModule(DynamoModule("bad_catch_mod", functions = listOf(badCatchRead)))
        }.toThrow(DynamoIrVerificationException::class)

        // 3. Register type compatibility
        val typeMismatch = DynamoFunctionDecl(
            id = "bad_types",
            name = "bad_types",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "entry",
                    listOf(
                        DynamoInstruction(DynamoOpcode.CONST_F64, dst = 0, immDouble = 1.5),
                        DynamoInstruction(DynamoOpcode.ADD_I32, dst = 1, srcA = 0, srcB = 0),
                        DynamoInstruction(DynamoOpcode.RETURN, srcA = 1)
                    )
                )
            ),
            registerCount = 2,
            registerTypes = listOf(DynamoType.F64, DynamoType.I32)
        )
        expect {
            verifier.verifyModule(DynamoModule("bad_type_mod", functions = listOf(typeMismatch)))
        }.toThrow(DynamoIrVerificationException::class)

        // Widening I8/U8/I16/Bool on I32 ops is permitted
        val wideningOk = DynamoIrBuilder(
            id = "widen_ok",
            params = listOf(DynamoParamDecl("b", DynamoType.U8)),
            returnType = DynamoType.I32
        ).apply {
            val rB = allocReg(DynamoType.U8)
            val rC = allocReg(DynamoType.I16)
            val rOut = allocReg(DynamoType.I32)
            loadParam(rB, 0)
            constI32(rC, 5)
            addI32(rOut, rB, rC)
            ret(rOut)
        }.build()
        verifier.verifyModule(DynamoModule("widen_mod", functions = listOf(wideningOk)), profile = DynamoIrProfile.PURE_NUMERIC)

        // 4. Declared import closure
        val importCaller = DynamoIrBuilder(id = "import_caller", returnType = DynamoType.Dynamic).apply {
            val rA = allocReg(DynamoType.F64)
            val rSin = allocReg(DynamoType.F64)
            val rLocal = allocReg(DynamoType.I32)
            val rExt = allocReg(DynamoType.Dynamic)
            constF64(rA, 1.0)
            callDirect(rSin, "math.sin", intArrayOf(rA)) // built-in intrinsic allowed
            callDirect(rLocal, "helper_fn") // in-module function allowed
            callDirect(rExt, "host.log", intArrayOf(rLocal)) // external call
            hostSyscall(rExt, "cap::net::get", intArrayOf(rExt)) // host syscall
            ret(rExt)
        }.build()
        val helperFn = DynamoIrBuilder(id = "helper_fn", returnType = DynamoType.I32).apply {
            val r0 = allocReg(DynamoType.I32)
            constI32(r0, 42)
            ret(r0)
        }.build()
        val importMod = DynamoModule("import_mod", functions = listOf(importCaller, helperFn))

        verifier.verifyModule(
            importMod,
            profile = DynamoIrProfile.SANDBOXED_PLUGIN,
            declaredImports = setOf("host.log", "cap::net::get")
        )
        expect {
            verifier.verifyModule(
                importMod,
                profile = DynamoIrProfile.SANDBOXED_PLUGIN,
                declaredImports = setOf("host.log") // missing cap::net::get
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verifyModule(
                importMod,
                profile = DynamoIrProfile.SANDBOXED_PLUGIN,
                declaredImports = setOf("cap::net::get") // missing host.log
            )
        }.toThrow(DynamoIrVerificationException::class)
    }
}
