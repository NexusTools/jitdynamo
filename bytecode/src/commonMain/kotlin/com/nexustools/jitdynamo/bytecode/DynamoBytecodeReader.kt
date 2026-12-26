package com.nexustools.jitdynamo.bytecode

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionTableDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoReExportDecl
import com.nexustools.jitdynamo.ir.DynamoReflectionMetadata
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoSourceSpan
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Bounds-checked, pre-materialization budget-enforcing `.dynbc` v1.0 decoder.
 */
object DynamoBytecodeReader {
    fun readModule(
        bytes: ByteArray,
        limits: DynamoBytecodeLimits = DynamoBytecodeLimits()
    ): DynamoModule {
        val container = parseContainer(bytes, limits, expectSingleFunction = false)
        val pools = decodePools(container, limits)
        val debugData = container.sections[DynamoBytecodeFormat.SECTION_DEBUG_INFO]?.let {
            decodeModuleDebugInfo(it, limits)
        }

        val fnSection = requireSection(container, DynamoBytecodeFormat.SECTION_FUNCTIONS, "FUNCTIONS")
        val fnTable = decodeFunctionsSection(fnSection, pools, debugData?.fnDebugs, limits)

        val declSection = requireSection(container, DynamoBytecodeFormat.SECTION_DECLARATIONS, "DECLARATIONS")
        val decls = decodeDeclarationsSection(declSection, pools, fnTable, debugData, limits)

        val headerSection = requireSection(container, DynamoBytecodeFormat.SECTION_MODULE_HEADER, "MODULE_HEADER")
        return decodeModuleHeaderSection(
            section = headerSection,
            pools = pools,
            fnTable = fnTable,
            decls = decls,
            sourceFile = debugData?.sourceFile ?: "<unknown>",
            limits = limits
        )
    }

    fun readFunction(
        bytes: ByteArray,
        limits: DynamoBytecodeLimits = DynamoBytecodeLimits()
    ): DynamoFunctionDecl {
        val container = parseContainer(bytes, limits, expectSingleFunction = true)
        val pools = decodePools(container, limits)
        val fnDebugs = container.sections[DynamoBytecodeFormat.SECTION_DEBUG_INFO]?.let {
            decodeFunctionDebugInfo(it, limits)
        }
        val fnSection = requireSection(container, DynamoBytecodeFormat.SECTION_FUNCTIONS, "FUNCTIONS")
        val fnTable = decodeFunctionsSection(fnSection, pools, fnDebugs, limits)
        if (fnTable.functions.size != 1) {
            throw DynamoBytecodeException(
                "Single-function bytecode expected 1 function, found ${fnTable.functions.size}"
            )
        }
        return fnTable.functions[0]
    }

    private class ParsedContainer(
        val featureFlags: Int,
        val sections: Map<Int, ByteCursor>
    )

    private class DecodedPools(
        val strings: List<String>,
        val symbols: List<String>,
        val types: List<DynamoType>,
        val blobs: List<ByteArray>,
        val regexes: List<DynamoRegexDescriptor>,
        val formatTemplates: List<DynamoFormatTemplateDescriptor>,
        val artifacts: List<DynamoPrecompiledArtifactDescriptor>,
        var remainingConstantBytes: Int
    ) {
        fun stringAt(id: Int): String {
            if (id !in strings.indices) {
                throw DynamoBytecodeException("String pool index $id out of bounds 0 until ${strings.size}")
            }
            return strings[id]
        }

        fun nullableStringAt(encoded: Int): String? =
            if (encoded == 0) null else stringAt(encoded - 1)

        fun symbolAt(id: Int): String {
            if (id !in symbols.indices) {
                throw DynamoBytecodeException("Symbol pool index $id out of bounds 0 until ${symbols.size}")
            }
            return symbols[id]
        }

        fun typeAt(id: Int): DynamoType {
            if (id !in types.indices) {
                throw DynamoBytecodeException("Type pool index $id out of bounds 0 until ${types.size}")
            }
            return types[id]
        }

        fun blobAt(id: Int): ByteArray {
            if (id !in blobs.indices) {
                throw DynamoBytecodeException("ByteBlob pool index $id out of bounds 0 until ${blobs.size}")
            }
            return blobs[id].copyOf()
        }

        fun regexAt(id: Int): DynamoRegexDescriptor {
            if (id !in regexes.indices) {
                throw DynamoBytecodeException("Regex pool index $id out of bounds 0 until ${regexes.size}")
            }
            return regexes[id]
        }

        fun formatTemplateAt(id: Int): DynamoFormatTemplateDescriptor {
            if (id !in formatTemplates.indices) {
                throw DynamoBytecodeException("FormatTemplate pool index $id out of bounds 0 until ${formatTemplates.size}")
            }
            return formatTemplates[id]
        }

        fun artifactAt(id: Int): DynamoPrecompiledArtifactDescriptor {
            if (id !in artifacts.indices) {
                throw DynamoBytecodeException("PrecompiledArtifact pool index $id out of bounds 0 until ${artifacts.size}")
            }
            val a = artifacts[id]
            return a.copy(binaryPayload = a.binaryPayload.copyOf())
        }
    }

    private class DecodedFunctions(
        val topLevelInitIdx: Int,
        val moduleFnIndices: IntArray,
        val functions: List<DynamoFunctionDecl>
    )

    private class DecodedClassDebug(
        val span: DynamoSourceSpan?,
        val nested: List<DecodedClassDebug>
    )

    private class DecodedNamespaceDebug(
        val span: DynamoSourceSpan?,
        val ifaceSpans: List<DynamoSourceSpan?>,
        val classDebugs: List<DecodedClassDebug>,
        val enumSpans: List<DynamoSourceSpan?>,
        val subDebugs: List<DecodedNamespaceDebug>
    )

    private class DecodedFunctionDebug(
        val span: DynamoSourceSpan?,
        val frameDescriptor: DynamoStackFrameDescriptor?,
        val blockLines: List<Map<Int, Int>>,
        val nested: List<DecodedFunctionDebug>
    )

    private class DecodedModuleDebug(
        val sourceFile: String,
        val ifaceSpans: List<DynamoSourceSpan?>,
        val classDebugs: List<DecodedClassDebug>,
        val enumSpans: List<DynamoSourceSpan?>,
        val nsDebugs: List<DecodedNamespaceDebug>,
        val fnDebugs: List<DecodedFunctionDebug>
    )

    private class DecodedDeclarations(
        val interfaces: List<DynamoInterfaceDecl>,
        val classes: List<DynamoClassDecl>,
        val enums: List<DynamoEnumDecl>,
        val namespaces: List<DynamoNamespaceDecl>,
        val exportDecls: List<DynamoExportDecl>,
        val reExports: List<DynamoReExportDecl>,
        val functionTables: List<DynamoFunctionTableDecl>
    )

    private fun parseContainer(
        bytes: ByteArray,
        limits: DynamoBytecodeLimits,
        expectSingleFunction: Boolean
    ): ParsedContainer {
        if (bytes.size > limits.maxBytes) {
            throw DynamoBytecodeException("Bytecode size ${bytes.size} exceeds maxBytes ${limits.maxBytes}")
        }
        if (bytes.size < 16) {
            throw DynamoBytecodeException("Truncated bytecode header: ${bytes.size} bytes")
        }
        val cursor = ByteCursor(bytes, 0, bytes.size)
        val m0 = cursor.readU8()
        val m1 = cursor.readU8()
        val m2 = cursor.readU8()
        val m3 = cursor.readU8()
        if (m0 != DynamoBytecodeFormat.MAGIC_0 ||
            m1 != DynamoBytecodeFormat.MAGIC_1 ||
            m2 != DynamoBytecodeFormat.MAGIC_2 ||
            m3 != DynamoBytecodeFormat.MAGIC_3
        ) {
            throw DynamoBytecodeException("Invalid bytecode magic header")
        }
        val major = cursor.readU16LE()
        val minor = cursor.readU16LE()
        if (major != DynamoBytecodeFormat.VERSION_MAJOR || minor > DynamoBytecodeFormat.VERSION_MINOR) {
            throw DynamoBytecodeException("Unsupported bytecode version $major.$minor")
        }
        val flags = cursor.readU32LE()
        val isSingleFn = (flags and DynamoBytecodeFormat.FLAG_SINGLE_FUNCTION) != 0
        if (expectSingleFunction && !isSingleFn) {
            throw DynamoBytecodeException("Bytecode container is a module, not a single function")
        }
        if (!expectSingleFunction && isSingleFn) {
            throw DynamoBytecodeException("Bytecode container is a single function, not a module")
        }
        val sectionCount = cursor.readU32LE()
        if (sectionCount < 0 || sectionCount > 32 || sectionCount * 5 > cursor.remaining) {
            throw DynamoBytecodeException("Invalid bytecode section count: $sectionCount")
        }

        val sections = LinkedHashMap<Int, ByteCursor>(sectionCount)
        for (i in 0 until sectionCount) {
            val sectionId = cursor.readU8()
            val payloadLen = cursor.readU32LE()
            if (payloadLen < 0 || payloadLen > cursor.remaining) {
                throw DynamoBytecodeException(
                    "Invalid section 0x${sectionId.toString(16)} length $payloadLen (remaining=${cursor.remaining})"
                )
            }
            if (sectionId in sections) {
                throw DynamoBytecodeException("Duplicate section 0x${sectionId.toString(16)}")
            }
            val slice = cursor.subCursor(payloadLen)
            sections[sectionId] = slice
        }
        if (cursor.remaining != 0) {
            throw DynamoBytecodeException("Trailing ${cursor.remaining} bytes after bytecode sections")
        }
        val hasDebugFlag = (flags and DynamoBytecodeFormat.FLAG_HAS_DEBUG_INFO) != 0
        val hasDebugSection = DynamoBytecodeFormat.SECTION_DEBUG_INFO in sections
        if (hasDebugFlag && !hasDebugSection) {
            throw DynamoBytecodeException("HAS_DEBUG_INFO flag set but DEBUG_INFO section is missing")
        }
        if (!hasDebugFlag && hasDebugSection) {
            throw DynamoBytecodeException("DEBUG_INFO section present without HAS_DEBUG_INFO flag")
        }
        return ParsedContainer(flags, sections)
    }

    private fun requireSection(container: ParsedContainer, sectionId: Int, name: String): ByteCursor =
        container.sections[sectionId]
            ?: throw DynamoBytecodeException("Missing required bytecode section $name (0x${sectionId.toString(16)})")

    private fun decodePools(container: ParsedContainer, limits: DynamoBytecodeLimits): DecodedPools {
        val budget = IntArray(1) { limits.maxConstantBytes }

        val strCursor = requireSection(container, DynamoBytecodeFormat.SECTION_STRINGS, "STRINGS")
        val strings = decodeStringsList(strCursor, limits, budget)
        strCursor.requireEnd("STRINGS")

        val symCursor = requireSection(container, DynamoBytecodeFormat.SECTION_SYMBOLS, "SYMBOLS")
        val symCount = symCursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "symbols")
        val symbols = ArrayList<String>(symCount)
        for (i in 0 until symCount) {
            val strId = symCursor.readVarUInt()
            if (strId !in strings.indices) {
                throw DynamoBytecodeException("Symbol[$i] string index $strId out of bounds 0 until ${strings.size}")
            }
            symbols.add(strings[strId])
        }
        symCursor.requireEnd("SYMBOLS")

        val typeCursor = requireSection(container, DynamoBytecodeFormat.SECTION_TYPES, "TYPES")
        val types = decodeTypesSection(typeCursor, strings, limits)
        typeCursor.requireEnd("TYPES")

        val blobCursor = requireSection(container, DynamoBytecodeFormat.SECTION_BYTE_BLOBS, "BYTE_BLOBS")
        val blobCount = blobCursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "byteBlobs")
        val blobs = ArrayList<ByteArray>(blobCount)
        for (i in 0 until blobCount) {
            val len = blobCursor.readVarUInt()
            consumeConstantBytes(budget, len, "byteBlob[$i]")
            blobs.add(blobCursor.readExactBytes(len))
        }
        blobCursor.requireEnd("BYTE_BLOBS")

        val pools = DecodedPools(
            strings = strings,
            symbols = symbols,
            types = types,
            blobs = blobs,
            regexes = emptyList(),
            formatTemplates = emptyList(),
            artifacts = emptyList(),
            remainingConstantBytes = budget[0]
        )

        val rxCursor = requireSection(container, DynamoBytecodeFormat.SECTION_REGEXES, "REGEXES")
        val rxCount = rxCursor.readCount(limits.maxPoolEntries, minElementBytes = 5, "regexes")
        val regexes = ArrayList<DynamoRegexDescriptor>(rxCount)
        for (i in 0 until rxCount) {
            val pattern = pools.stringAt(rxCursor.readVarUInt())
            val flagsStr = pools.stringAt(rxCursor.readVarUInt())
            val dialect = DynamoBytecodeFormat.regexDialectFromWire(rxCursor.readU8())
            val delimCode = rxCursor.readVarUInt()
            if (delimCode !in Char.MIN_VALUE.code..Char.MAX_VALUE.code) {
                throw DynamoBytecodeException("Invalid regex delimiter code: $delimCode")
            }
            val groupCount = rxCursor.readCount(limits.maxPoolEntries, minElementBytes = 2, "regex.namedGroups")
            val groups = LinkedHashMap<String, Int>(groupCount)
            for (g in 0 until groupCount) {
                val gName = pools.stringAt(rxCursor.readVarUInt())
                val gIdx = rxCursor.readVarSInt()
                groups[gName] = gIdx
            }
            regexes.add(
                DynamoRegexDescriptor(
                    pattern = pattern,
                    flags = flagsStr,
                    dialect = dialect,
                    delimiter = delimCode.toChar(),
                    namedGroups = groups
                )
            )
        }
        rxCursor.requireEnd("REGEXES")

        val ftCursor = requireSection(container, DynamoBytecodeFormat.SECTION_FORMAT_TEMPLATES, "FORMAT_TEMPLATES")
        val ftCount = ftCursor.readCount(limits.maxPoolEntries, minElementBytes = 3, "formatTemplates")
        val formatTemplates = ArrayList<DynamoFormatTemplateDescriptor>(ftCount)
        for (i in 0 until ftCount) {
            val kind = DynamoBytecodeFormat.formatTemplateKindFromWire(ftCursor.readU8())
            val rawPattern = pools.stringAt(ftCursor.readVarUInt())
            val segCount = ftCursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "formatTemplate.segments")
            val segments = ArrayList<String>(segCount)
            for (s in 0 until segCount) {
                segments.add(pools.stringAt(ftCursor.readVarUInt()))
            }
            formatTemplates.add(DynamoFormatTemplateDescriptor(kind, rawPattern, segments))
        }
        ftCursor.requireEnd("FORMAT_TEMPLATES")

        val artCursor = requireSection(container, DynamoBytecodeFormat.SECTION_PRECOMPILED_ARTIFACTS, "PRECOMPILED_ARTIFACTS")
        val artCount = artCursor.readCount(limits.maxPoolEntries, minElementBytes = 4, "precompiledArtifacts")
        val artifacts = ArrayList<DynamoPrecompiledArtifactDescriptor>(artCount)
        for (i in 0 until artCount) {
            val kindTag = pools.stringAt(artCursor.readVarUInt())
            val key = pools.stringAt(artCursor.readVarUInt())
            val payload = readAnyMap(artCursor, pools, limits, depth = 0)
            val binaryPayload = pools.blobAt(artCursor.readVarUInt())
            artifacts.add(DynamoPrecompiledArtifactDescriptor(kindTag, key, payload, binaryPayload))
        }
        artCursor.requireEnd("PRECOMPILED_ARTIFACTS")

        return DecodedPools(
            strings = strings,
            symbols = symbols,
            types = types,
            blobs = blobs,
            regexes = regexes,
            formatTemplates = formatTemplates,
            artifacts = artifacts,
            remainingConstantBytes = budget[0]
        )
    }

    private fun decodeStringsList(
        cursor: ByteCursor,
        limits: DynamoBytecodeLimits,
        budget: IntArray
    ): List<String> {
        val count = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "strings")
        val list = ArrayList<String>(count)
        for (i in 0 until count) {
            val len = cursor.readVarUInt()
            consumeConstantBytes(budget, len, "string[$i]")
            list.add(cursor.readUtf8(len))
        }
        return list
    }

    private fun consumeConstantBytes(budget: IntArray, len: Int, label: String) {
        if (len < 0 || len > budget[0]) {
            throw DynamoBytecodeException("Constant byte budget exceeded at $label: len=$len, remaining=${budget[0]}")
        }
        budget[0] -= len
    }

    private fun decodeTypesSection(
        cursor: ByteCursor,
        strings: List<String>,
        limits: DynamoBytecodeLimits
    ): List<DynamoType> {
        val count = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "types")
        val types = ArrayList<DynamoType>(count)
        val depths = IntArray(count)

        fun typeRef(currentIdx: Int, targetId: Int): Pair<DynamoType, Int> {
            if (targetId < 0 || targetId >= currentIdx) {
                throw DynamoBytecodeException(
                    "Invalid forward or negative type reference $targetId at type[$currentIdx]"
                )
            }
            return types[targetId] to depths[targetId]
        }

        fun stringRef(strId: Int): String {
            if (strId !in strings.indices) {
                throw DynamoBytecodeException("Type string index $strId out of bounds 0 until ${strings.size}")
            }
            return strings[strId]
        }

        for (i in 0 until count) {
            val tag = cursor.readU8()
            var depth = 1
            val type: DynamoType = when (tag) {
                DynamoBytecodeFormat.TYPE_VOID -> DynamoType.Void
                DynamoBytecodeFormat.TYPE_BOOL -> DynamoType.Bool
                DynamoBytecodeFormat.TYPE_I8 -> DynamoType.I8
                DynamoBytecodeFormat.TYPE_U8 -> DynamoType.U8
                DynamoBytecodeFormat.TYPE_I16 -> DynamoType.I16
                DynamoBytecodeFormat.TYPE_I32 -> DynamoType.I32
                DynamoBytecodeFormat.TYPE_I64 -> DynamoType.I64
                DynamoBytecodeFormat.TYPE_F32 -> DynamoType.F32
                DynamoBytecodeFormat.TYPE_F64 -> DynamoType.F64
                DynamoBytecodeFormat.TYPE_STR -> DynamoType.Str
                DynamoBytecodeFormat.TYPE_DYNAMIC -> DynamoType.Dynamic
                DynamoBytecodeFormat.TYPE_REF -> DynamoType.Ref(stringRef(cursor.readVarUInt()))
                DynamoBytecodeFormat.TYPE_GENERIC_REF -> {
                    val fqn = stringRef(cursor.readVarUInt())
                    val argCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "GenericRef.args")
                    var maxChild = 0
                    val args = ArrayList<DynamoType>(argCount)
                    for (a in 0 until argCount) {
                        val (child, cd) = typeRef(i, cursor.readVarUInt())
                        args.add(child)
                        if (cd > maxChild) maxChild = cd
                    }
                    depth = 1 + maxChild
                    DynamoType.GenericRef(fqn, args)
                }
                DynamoBytecodeFormat.TYPE_UNION -> {
                    val elemCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "Union.types")
                    var maxChild = 0
                    val list = ArrayList<DynamoType>(elemCount)
                    for (a in 0 until elemCount) {
                        val (child, cd) = typeRef(i, cursor.readVarUInt())
                        list.add(child)
                        if (cd > maxChild) maxChild = cd
                    }
                    depth = 1 + maxChild
                    DynamoType.Union(list)
                }
                DynamoBytecodeFormat.TYPE_ARRAY_OF -> {
                    val (elem, cd) = typeRef(i, cursor.readVarUInt())
                    depth = 1 + cd
                    DynamoType.ArrayOf(elem)
                }
                DynamoBytecodeFormat.TYPE_MAP_OF -> {
                    val (k, kd) = typeRef(i, cursor.readVarUInt())
                    val (v, vd) = typeRef(i, cursor.readVarUInt())
                    depth = 1 + maxOf(kd, vd)
                    DynamoType.MapOf(k, v)
                }
                DynamoBytecodeFormat.TYPE_TUPLE -> {
                    val elemCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "Tuple.elements")
                    var maxChild = 0
                    val list = ArrayList<DynamoType>(elemCount)
                    for (a in 0 until elemCount) {
                        val (child, cd) = typeRef(i, cursor.readVarUInt())
                        list.add(child)
                        if (cd > maxChild) maxChild = cd
                    }
                    depth = 1 + maxChild
                    DynamoType.Tuple(list)
                }
                DynamoBytecodeFormat.TYPE_NULLABLE -> {
                    val (inner, cd) = typeRef(i, cursor.readVarUInt())
                    depth = 1 + cd
                    DynamoType.Nullable(inner)
                }
                DynamoBytecodeFormat.TYPE_BY_REF -> {
                    val (inner, cd) = typeRef(i, cursor.readVarUInt())
                    depth = 1 + cd
                    DynamoType.ByRef(inner)
                }
                DynamoBytecodeFormat.TYPE_TYPE_VAR -> {
                    val name = stringRef(cursor.readVarUInt())
                    val boundCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "TypeVar.upperBounds")
                    var maxChild = 0
                    val bounds = ArrayList<DynamoType>(boundCount)
                    for (a in 0 until boundCount) {
                        val (child, cd) = typeRef(i, cursor.readVarUInt())
                        bounds.add(child)
                        if (cd > maxChild) maxChild = cd
                    }
                    depth = 1 + maxChild
                    DynamoType.TypeVar(name, bounds)
                }
                DynamoBytecodeFormat.TYPE_FUNCTION_TYPE -> {
                    val isAsync = readBoolByte(cursor, "FunctionType.isAsync")
                    val paramCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "FunctionType.params")
                    var maxChild = 0
                    val params = ArrayList<DynamoType>(paramCount)
                    for (a in 0 until paramCount) {
                        val (child, cd) = typeRef(i, cursor.readVarUInt())
                        params.add(child)
                        if (cd > maxChild) maxChild = cd
                    }
                    val (ret, rd) = typeRef(i, cursor.readVarUInt())
                    depth = 1 + maxOf(maxChild, rd)
                    DynamoType.FunctionType(params, ret, isAsync)
                }
                else -> throw DynamoBytecodeException("Unknown DynamoType wire tag: $tag")
            }
            if (depth > limits.maxTypeNestingDepth) {
                throw DynamoBytecodeException(
                    "Type nesting depth $depth exceeds maxTypeNestingDepth ${limits.maxTypeNestingDepth}"
                )
            }
            depths[i] = depth
            types.add(type)
        }
        return types
    }

    private fun decodeModuleDebugInfo(
        cursor: ByteCursor,
        limits: DynamoBytecodeLimits
    ): DecodedModuleDebug {
        val budget = IntArray(1) { limits.maxConstantBytes }
        val dbgStrings = decodeStringsList(cursor, limits, budget)
        val sourceFile = dbgStringAt(dbgStrings, cursor.readVarUInt())

        val ifaceCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 1, "debug.interfaces")
        val ifaceSpans = ArrayList<DynamoSourceSpan?>(ifaceCount)
        for (i in 0 until ifaceCount) ifaceSpans.add(readDebugSpan(cursor, dbgStrings))

        val clsCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 2, "debug.classes")
        val classDebugs = ArrayList<DecodedClassDebug>(clsCount)
        for (i in 0 until clsCount) classDebugs.add(readClassDebug(cursor, dbgStrings, limits, 0))

        val enumCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 1, "debug.enums")
        val enumSpans = ArrayList<DynamoSourceSpan?>(enumCount)
        for (i in 0 until enumCount) enumSpans.add(readDebugSpan(cursor, dbgStrings))

        val nsCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "debug.namespaces")
        val nsDebugs = ArrayList<DecodedNamespaceDebug>(nsCount)
        for (i in 0 until nsCount) nsDebugs.add(readNamespaceDebug(cursor, dbgStrings, limits, 0))

        val fnCount = cursor.readCount(limits.maxFunctions, minElementBytes = 4, "debug.functions")
        val fnDebugs = ArrayList<DecodedFunctionDebug>(fnCount)
        for (i in 0 until fnCount) fnDebugs.add(readFunctionDebug(cursor, dbgStrings, limits, 0))

        cursor.requireEnd("DEBUG_INFO")
        return DecodedModuleDebug(sourceFile, ifaceSpans, classDebugs, enumSpans, nsDebugs, fnDebugs)
    }

    private fun decodeFunctionDebugInfo(
        cursor: ByteCursor,
        limits: DynamoBytecodeLimits
    ): List<DecodedFunctionDebug> {
        val budget = IntArray(1) { limits.maxConstantBytes }
        val dbgStrings = decodeStringsList(cursor, limits, budget)
        val fnCount = cursor.readCount(limits.maxFunctions, minElementBytes = 4, "debug.functions")
        val fnDebugs = ArrayList<DecodedFunctionDebug>(fnCount)
        for (i in 0 until fnCount) fnDebugs.add(readFunctionDebug(cursor, dbgStrings, limits, 0))
        cursor.requireEnd("DEBUG_INFO")
        return fnDebugs
    }

    private fun readClassDebug(
        cursor: ByteCursor,
        dbgStrings: List<String>,
        limits: DynamoBytecodeLimits,
        depth: Int
    ): DecodedClassDebug {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Nested class debug depth exceeded ${limits.maxTypeNestingDepth}")
        }
        val span = readDebugSpan(cursor, dbgStrings)
        val nestedCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 2, "debug.nestedClasses")
        val nested = ArrayList<DecodedClassDebug>(nestedCount)
        for (i in 0 until nestedCount) nested.add(readClassDebug(cursor, dbgStrings, limits, depth + 1))
        return DecodedClassDebug(span, nested)
    }

    private fun readNamespaceDebug(
        cursor: ByteCursor,
        dbgStrings: List<String>,
        limits: DynamoBytecodeLimits,
        depth: Int
    ): DecodedNamespaceDebug {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Nested namespace debug depth exceeded ${limits.maxTypeNestingDepth}")
        }
        val span = readDebugSpan(cursor, dbgStrings)
        val ifaceCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 1, "debug.ns.interfaces")
        val ifaceSpans = ArrayList<DynamoSourceSpan?>(ifaceCount)
        for (i in 0 until ifaceCount) ifaceSpans.add(readDebugSpan(cursor, dbgStrings))

        val clsCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 2, "debug.ns.classes")
        val clsDebugs = ArrayList<DecodedClassDebug>(clsCount)
        for (i in 0 until clsCount) clsDebugs.add(readClassDebug(cursor, dbgStrings, limits, 0))

        val enumCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 1, "debug.ns.enums")
        val enumSpans = ArrayList<DynamoSourceSpan?>(enumCount)
        for (i in 0 until enumCount) enumSpans.add(readDebugSpan(cursor, dbgStrings))

        val subCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "debug.ns.namespaces")
        val subDebugs = ArrayList<DecodedNamespaceDebug>(subCount)
        for (i in 0 until subCount) subDebugs.add(readNamespaceDebug(cursor, dbgStrings, limits, depth + 1))

        return DecodedNamespaceDebug(span, ifaceSpans, clsDebugs, enumSpans, subDebugs)
    }

    private fun readFunctionDebug(
        cursor: ByteCursor,
        dbgStrings: List<String>,
        limits: DynamoBytecodeLimits,
        depth: Int
    ): DecodedFunctionDebug {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Nested function debug depth exceeded ${limits.maxTypeNestingDepth}")
        }
        val span = readDebugSpan(cursor, dbgStrings)
        val hasFd = readBoolByte(cursor, "debug.hasFrameDescriptor")
        val fd = if (!hasFd) {
            null
        } else {
            val canonicalId = dbgStringAt(dbgStrings, cursor.readVarUInt())
            val origCls = readNullableDbgString(cursor, dbgStrings)
            val origFn = dbgStringAt(dbgStrings, cursor.readVarUInt())
            val origNs = dbgStringAt(dbgStrings, cursor.readVarUInt())
            val srcFile = dbgStringAt(dbgStrings, cursor.readVarUInt())
            val isStatic = readBoolByte(cursor, "debug.frameDescriptor.isStatic")
            val callKind = dbgStringAt(dbgStrings, cursor.readVarUInt())
            DynamoStackFrameDescriptor(canonicalId, origCls, origFn, origNs, srcFile, isStatic, callKind)
        }
        val blockCount = cursor.readCount(limits.maxBlocksPerFunction, minElementBytes = 1, "debug.blocks")
        val blockLines = ArrayList<Map<Int, Int>>(blockCount)
        for (b in 0 until blockCount) {
            val lineCount = cursor.readCount(limits.maxInstructionsPerFunction, minElementBytes = 2, "debug.blockLines")
            val map = HashMap<Int, Int>(lineCount)
            for (l in 0 until lineCount) {
                val instrIdx = cursor.readVarUInt()
                val line = cursor.readVarSInt()
                map[instrIdx] = line
            }
            blockLines.add(map)
        }
        val nestedCount = cursor.readCount(limits.maxFunctions, minElementBytes = 4, "debug.nestedFunctions")
        val nested = ArrayList<DecodedFunctionDebug>(nestedCount)
        for (n in 0 until nestedCount) {
            nested.add(readFunctionDebug(cursor, dbgStrings, limits, depth + 1))
        }
        return DecodedFunctionDebug(span, fd, blockLines, nested)
    }

    private fun readDebugSpan(cursor: ByteCursor, dbgStrings: List<String>): DynamoSourceSpan? {
        if (!readBoolByte(cursor, "debug.hasSpan")) return null
        val file = dbgStringAt(dbgStrings, cursor.readVarUInt())
        val startLine = cursor.readVarSInt()
        val startColumn = cursor.readVarSInt()
        val endLine = cursor.readVarSInt()
        val endColumn = cursor.readVarSInt()
        return DynamoSourceSpan(file, startLine, startColumn, endLine, endColumn)
    }

    private fun readNullableDbgString(cursor: ByteCursor, dbgStrings: List<String>): String? {
        val enc = cursor.readVarUInt()
        return if (enc == 0) null else dbgStringAt(dbgStrings, enc - 1)
    }

    private fun dbgStringAt(dbgStrings: List<String>, idx: Int): String {
        if (idx !in dbgStrings.indices) {
            throw DynamoBytecodeException("Debug string index $idx out of bounds 0 until ${dbgStrings.size}")
        }
        return dbgStrings[idx]
    }

    private fun decodeFunctionsSection(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnDebugs: List<DecodedFunctionDebug>?,
        limits: DynamoBytecodeLimits
    ): DecodedFunctions {
        val topLevelInitIdx = cursor.readVarSInt()
        val modFnCount = cursor.readCount(limits.maxFunctions, minElementBytes = 1, "moduleFnIndices")
        val modFnIndices = IntArray(modFnCount) { cursor.readVarUInt() }
        val fnCount = cursor.readCount(limits.maxFunctions, minElementBytes = 10, "functions")
        if (fnDebugs != null && fnDebugs.size != fnCount) {
            throw DynamoBytecodeException(
                "DEBUG_INFO function count (${fnDebugs.size}) != FUNCTIONS count ($fnCount)"
            )
        }
        val totalFnCounter = IntArray(1)
        val functions = ArrayList<DynamoFunctionDecl>(fnCount)
        for (i in 0 until fnCount) {
            functions.add(
                readFunctionDecl(
                    cursor = cursor,
                    pools = pools,
                    debug = fnDebugs?.get(i),
                    limits = limits,
                    totalFnCounter = totalFnCounter,
                    depth = 0
                )
            )
        }
        if (topLevelInitIdx != -1 && topLevelInitIdx !in functions.indices) {
            throw DynamoBytecodeException("topLevelInitFnIdx $topLevelInitIdx out of bounds 0 until ${functions.size}")
        }
        for (idx in modFnIndices) {
            if (idx !in functions.indices) {
                throw DynamoBytecodeException("moduleFnIndex $idx out of bounds 0 until ${functions.size}")
            }
        }
        cursor.requireEnd("FUNCTIONS")
        return DecodedFunctions(topLevelInitIdx, modFnIndices, functions)
    }

    private fun readFunctionDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        debug: DecodedFunctionDebug?,
        limits: DynamoBytecodeLimits,
        totalFnCounter: IntArray,
        depth: Int
    ): DynamoFunctionDecl {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Nested function depth exceeded ${limits.maxTypeNestingDepth}")
        }
        if (++totalFnCounter[0] > limits.maxFunctions) {
            throw DynamoBytecodeException("Total function count exceeds maxFunctions ${limits.maxFunctions}")
        }
        val id = pools.stringAt(cursor.readVarUInt())
        val name = pools.stringAt(cursor.readVarUInt())
        val paramCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 4, "function.params")
        val params = ArrayList<DynamoParamDecl>(paramCount)
        for (i in 0 until paramCount) {
            params.add(readParamDecl(cursor, pools, limits))
        }
        val returnType = pools.typeAt(cursor.readVarUInt())
        val fnFlags = cursor.readU8()
        if ((fnFlags and 0x07.inv()) != 0) {
            throw DynamoBytecodeException("Invalid function flags: 0x${fnFlags.toString(16)}")
        }
        val isAsync = (fnFlags and 1) != 0
        val isGenerator = (fnFlags and 2) != 0
        val isExported = (fnFlags and 4) != 0
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())

        val captureNames = readStringList(cursor, pools, limits.maxRegisters, "captureNames")
        val capByRefCount = cursor.readCount(limits.maxRegisters, minElementBytes = 1, "captureIsByRef")
        val captureIsByRef = BooleanArray(capByRefCount) { readBoolByte(cursor, "captureIsByRef[$it]") }

        val registerCount = cursor.readVarUInt()
        if (registerCount > limits.maxRegisters) {
            throw DynamoBytecodeException("registerCount $registerCount exceeds maxRegisters ${limits.maxRegisters}")
        }
        val regTypeCount = cursor.readCount(limits.maxRegisters, minElementBytes = 1, "registerTypes")
        if (regTypeCount != registerCount) {
            throw DynamoBytecodeException("registerTypes.size ($regTypeCount) != registerCount ($registerCount)")
        }
        val registerTypes = ArrayList<DynamoType>(regTypeCount)
        for (i in 0 until regTypeCount) {
            registerTypes.add(pools.typeAt(cursor.readVarUInt()))
        }

        val constantPool = readConstantPool(cursor, pools, limits)
        val icSlotNames = readStringList(cursor, pools, limits.maxPoolEntries, "icSlotNames")
        val typeParameters = readStringList(cursor, pools, limits.maxDeclarations, "typeParameters")
        val effects = DynamoBytecodeFormat.effectsFromWire(cursor.readVarUInt())
        val reflection = readNullableReflection(cursor, pools, limits)
        val annotations = readAnnotations(cursor, pools, limits)
        val docComment = pools.nullableStringAt(cursor.readVarUInt())

        val tryCount = cursor.readCount(limits.maxBlocksPerFunction, minElementBytes = 6, "tryRegions")
        val tryRegions = ArrayList<DynamoTryRegion>(tryCount)
        for (i in 0 until tryCount) {
            val tryStart = cursor.readVarSInt()
            val tryEnd = cursor.readVarSInt()
            val catchBlock = cursor.readVarSInt()
            val finallyBlock = cursor.readVarSInt()
            val catchReg = cursor.readVarSInt()
            val catchTypeFqn = pools.nullableStringAt(cursor.readVarUInt())
            tryRegions.add(DynamoTryRegion(tryStart, tryEnd, catchBlock, finallyBlock, catchReg, catchTypeFqn))
        }

        val blockCount = cursor.readCount(limits.maxBlocksPerFunction, minElementBytes = 3, "blocks")
        if (debug != null && debug.blockLines.size != blockCount) {
            throw DynamoBytecodeException(
                "DEBUG_INFO block count (${debug.blockLines.size}) != function '$id' block count ($blockCount)"
            )
        }
        val blocks = ArrayList<DynamoBasicBlock>(blockCount)
        var totalInstrs = 0
        for (b in 0 until blockCount) {
            val blockId = cursor.readVarUInt()
            val label = pools.stringAt(cursor.readVarUInt())
            val instrCount = cursor.readCount(limits.maxInstructionsPerFunction, minElementBytes = 2, "instructions")
            totalInstrs += instrCount
            if (totalInstrs > limits.maxInstructionsPerFunction) {
                throw DynamoBytecodeException(
                    "Function '$id' instruction count $totalInstrs exceeds maxInstructionsPerFunction ${limits.maxInstructionsPerFunction}"
                )
            }
            val linesMap = debug?.blockLines?.get(b)
            val instrs = ArrayList<DynamoInstruction>(instrCount)
            for (k in 0 until instrCount) {
                val line = linesMap?.get(k) ?: -1
                instrs.add(readInstruction(cursor, pools, limits, line))
            }
            blocks.add(DynamoBasicBlock(blockId, label, instrs))
        }

        val nestedCount = cursor.readCount(limits.maxFunctions, minElementBytes = 10, "nestedFunctions")
        if (debug != null && debug.nested.size != nestedCount) {
            throw DynamoBytecodeException(
                "DEBUG_INFO nested function count (${debug.nested.size}) != function '$id' nested count ($nestedCount)"
            )
        }
        val nested = ArrayList<DynamoFunctionDecl>(nestedCount)
        for (n in 0 until nestedCount) {
            nested.add(
                readFunctionDecl(
                    cursor = cursor,
                    pools = pools,
                    debug = debug?.nested?.get(n),
                    limits = limits,
                    totalFnCounter = totalFnCounter,
                    depth = depth + 1
                )
            )
        }

        return DynamoFunctionDecl(
            id = id,
            name = name,
            params = params,
            returnType = returnType,
            isAsync = isAsync,
            isGenerator = isGenerator,
            captureNames = captureNames,
            captureIsByRef = captureIsByRef,
            blocks = blocks,
            tryRegions = tryRegions,
            registerCount = registerCount,
            registerTypes = registerTypes,
            constantPool = constantPool,
            icSlotNames = icSlotNames,
            nestedFunctions = nested,
            sourceSpan = debug?.span,
            visibility = visibility,
            isExported = isExported,
            typeParameters = typeParameters,
            effects = effects,
            reflection = reflection,
            frameDescriptor = debug?.frameDescriptor,
            annotations = annotations,
            docComment = docComment
        )
    }

    private fun readParamDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits
    ): DynamoParamDecl {
        val name = pools.stringAt(cursor.readVarUInt())
        val type = pools.typeAt(cursor.readVarUInt())
        val defaultFnId = pools.nullableStringAt(cursor.readVarUInt())
        val flags = cursor.readU8()
        if ((flags and 0x07.inv()) != 0) {
            throw DynamoBytecodeException("Invalid param flags: 0x${flags.toString(16)}")
        }
        val isVariadic = (flags and 1) != 0
        val isByRef = (flags and 2) != 0
        val hasDefault = (flags and 4) != 0
        val defaultValue = readAnyValue(cursor, pools, limits, depth = 0)
        val annotations = readAnnotations(cursor, pools, limits)
        return DynamoParamDecl(
            name = name,
            type = type,
            defaultValueFunctionId = defaultFnId,
            isVariadic = isVariadic,
            isByRef = isByRef,
            annotations = annotations,
            defaultValue = defaultValue,
            hasDefaultValue = hasDefault
        )
    }

    private fun readConstantPool(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits
    ): DynamoConstantPool {
        val intCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.ints")
        val ints = LongArray(intCount) { cursor.readVarSLong() }

        val doubleCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 8, "pool.doubles")
        val doubles = DoubleArray(doubleCount) { Double.fromBits(cursor.readU64LE()) }

        val strCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.strings")
        val strings = Array(strCount) { pools.stringAt(cursor.readVarUInt()) }

        val symCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.symbols")
        val symbols = Array(symCount) { pools.symbolAt(cursor.readVarUInt()) }

        val blobCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.byteBlobs")
        val byteBlobs = Array(blobCount) { pools.blobAt(cursor.readVarUInt()) }

        val rxCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.regexDescriptors")
        val regexDescriptors = Array(rxCount) { pools.regexAt(cursor.readVarUInt()) }

        val ftCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.formatTemplates")
        val formatTemplates = Array(ftCount) { pools.formatTemplateAt(cursor.readVarUInt()) }

        val artCount = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "pool.precompiledArtifacts")
        val precompiledArtifacts = Array(artCount) { pools.artifactAt(cursor.readVarUInt()) }

        return DynamoConstantPool(
            ints = ints,
            doubles = doubles,
            strings = strings,
            symbols = symbols,
            byteBlobs = byteBlobs,
            regexDescriptors = regexDescriptors,
            formatTemplates = formatTemplates,
            precompiledArtifacts = precompiledArtifacts
        )
    }

    private fun readInstruction(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits,
        line: Int
    ): DynamoInstruction {
        val wireCode = cursor.readU16LE()
        val entry = DynamoOpcodeWireTable.entryForWireCode(wireCode)
        val mask = entry.operandMask

        val dst = if ((mask and DynamoOpcodeWireTable.OP_DST) != 0) cursor.readVarSInt() else -1
        val srcA = if ((mask and DynamoOpcodeWireTable.OP_SRC_A) != 0) cursor.readVarSInt() else -1
        val srcB = if ((mask and DynamoOpcodeWireTable.OP_SRC_B) != 0) cursor.readVarSInt() else -1
        val srcC = if ((mask and DynamoOpcodeWireTable.OP_SRC_C) != 0) cursor.readVarSInt() else -1
        val constIndex = if ((mask and DynamoOpcodeWireTable.OP_CONST_INDEX) != 0) cursor.readVarSInt() else -1
        val symbolIndex = if ((mask and DynamoOpcodeWireTable.OP_SYMBOL_INDEX) != 0) cursor.readVarSInt() else -1
        val immLong = if ((mask and DynamoOpcodeWireTable.OP_IMM_LONG) != 0) cursor.readVarSLong() else 0L
        val immDouble = if ((mask and DynamoOpcodeWireTable.OP_IMM_DOUBLE) != 0) {
            Double.fromBits(cursor.readU64LE())
        } else {
            0.0
        }
        val immBool = if ((mask and DynamoOpcodeWireTable.OP_IMM_BOOL) != 0) {
            readBoolByte(cursor, "instr.immBool")
        } else {
            false
        }
        val icSlot = if ((mask and DynamoOpcodeWireTable.OP_IC_SLOT) != 0) cursor.readVarSInt() else -1
        val targetBlock = if ((mask and DynamoOpcodeWireTable.OP_TARGET_BLOCK) != 0) cursor.readVarSInt() else -1
        val falseBlock = if ((mask and DynamoOpcodeWireTable.OP_FALSE_BLOCK) != 0) cursor.readVarSInt() else -1
        val predicate = if ((mask and DynamoOpcodeWireTable.OP_PREDICATE) != 0) {
            DynamoBytecodeFormat.predicateFromWire(cursor.readU8())
        } else {
            com.nexustools.jitdynamo.ir.DynamoCmpPredicate.EQ
        }
        val switchKeys: LongArray
        val switchTargets: IntArray
        if ((mask and DynamoOpcodeWireTable.OP_SWITCH) != 0) {
            val caseCount = cursor.readCount(limits.maxSwitchCases, minElementBytes = 2, "switchCases")
            switchKeys = LongArray(caseCount) { cursor.readVarSLong() }
            switchTargets = IntArray(caseCount) { cursor.readVarSInt() }
        } else {
            switchKeys = DynamoInstruction.EMPTY_LONG_ARRAY
            switchTargets = DynamoInstruction.EMPTY_INT_ARRAY
        }
        val argRegs = if ((mask and DynamoOpcodeWireTable.OP_ARG_REGS) != 0) {
            val argCount = cursor.readCount(limits.maxArgRegs, minElementBytes = 1, "argRegs")
            if (argCount == 0) {
                DynamoInstruction.EMPTY_INT_ARRAY
            } else {
                IntArray(argCount) { cursor.readVarSInt() }
            }
        } else {
            DynamoInstruction.EMPTY_INT_ARRAY
        }
        val typeArg = if ((mask and DynamoOpcodeWireTable.OP_TYPE_ARG) != 0) {
            val enc = cursor.readVarUInt()
            if (enc == 0) null else pools.typeAt(enc - 1)
        } else {
            null
        }

        return DynamoInstruction(
            opcode = entry.opcode,
            dst = dst,
            srcA = srcA,
            srcB = srcB,
            srcC = srcC,
            constIndex = constIndex,
            symbolIndex = symbolIndex,
            immLong = immLong,
            immDouble = immDouble,
            immBool = immBool,
            icSlot = icSlot,
            targetBlock = targetBlock,
            falseBlock = falseBlock,
            predicate = predicate,
            switchKeys = switchKeys,
            switchTargets = switchTargets,
            argRegs = argRegs,
            typeArg = typeArg,
            line = line
        )
    }

    private fun decodeDeclarationsSection(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        debugData: DecodedModuleDebug?,
        limits: DynamoBytecodeLimits
    ): DecodedDeclarations {
        val declCounter = IntArray(1)

        val ifaceCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 6, "interfaces")
        if (debugData != null && debugData.ifaceSpans.size != ifaceCount) {
            throw DynamoBytecodeException("DEBUG_INFO interface count mismatch")
        }
        val interfaces = ArrayList<DynamoInterfaceDecl>(ifaceCount)
        for (i in 0 until ifaceCount) {
            interfaces.add(readInterfaceDecl(cursor, pools, fnTable, debugData?.ifaceSpans?.get(i), limits, declCounter))
        }

        val clsCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 10, "classes")
        if (debugData != null && debugData.classDebugs.size != clsCount) {
            throw DynamoBytecodeException("DEBUG_INFO class count mismatch")
        }
        val classes = ArrayList<DynamoClassDecl>(clsCount)
        for (i in 0 until clsCount) {
            classes.add(readClassDecl(cursor, pools, fnTable, debugData?.classDebugs?.get(i), limits, declCounter, 0))
        }

        val enumCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 8, "enums")
        if (debugData != null && debugData.enumSpans.size != enumCount) {
            throw DynamoBytecodeException("DEBUG_INFO enum count mismatch")
        }
        val enums = ArrayList<DynamoEnumDecl>(enumCount)
        for (i in 0 until enumCount) {
            enums.add(readEnumDecl(cursor, pools, fnTable, debugData?.enumSpans?.get(i), limits, declCounter))
        }

        val nsCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 10, "namespaces")
        if (debugData != null && debugData.nsDebugs.size != nsCount) {
            throw DynamoBytecodeException("DEBUG_INFO namespace count mismatch")
        }
        val namespaces = ArrayList<DynamoNamespaceDecl>(nsCount)
        for (i in 0 until nsCount) {
            namespaces.add(readNamespaceDecl(cursor, pools, fnTable, debugData?.nsDebugs?.get(i), limits, declCounter, 0))
        }

        val expCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 4, "exportDecls")
        val exportDecls = ArrayList<DynamoExportDecl>(expCount)
        for (i in 0 until expCount) {
            countDecl(declCounter, limits)
            val exportedName = pools.stringAt(cursor.readVarUInt())
            val localSymbolName = pools.stringAt(cursor.readVarUInt())
            val kind = DynamoBytecodeFormat.exportKindFromWire(cursor.readU8())
            val isDefault = readBoolByte(cursor, "exportDecl.isDefault")
            exportDecls.add(DynamoExportDecl(exportedName, localSymbolName, kind, isDefault))
        }

        val reExpCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 4, "reExports")
        val reExports = ArrayList<DynamoReExportDecl>(reExpCount)
        for (i in 0 until reExpCount) {
            countDecl(declCounter, limits)
            val fromModule = pools.stringAt(cursor.readVarUInt())
            val exportedName = pools.nullableStringAt(cursor.readVarUInt())
            val localName = pools.nullableStringAt(cursor.readVarUInt())
            val isWildcard = readBoolByte(cursor, "reExport.isWildcard")
            reExports.add(DynamoReExportDecl(fromModule, exportedName, localName, isWildcard))
        }

        val functionTables = if (cursor.remaining > 0) {
            val tblCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 2, "functionTables")
            val list = ArrayList<DynamoFunctionTableDecl>(tblCount)
            for (i in 0 until tblCount) {
                countDecl(declCounter, limits)
                val name = pools.stringAt(cursor.readVarUInt())
                val fnIds = readStringList(cursor, pools, limits.maxDeclarations, "functionTable.functionIds")
                list.add(DynamoFunctionTableDecl(name, fnIds))
            }
            list
        } else {
            emptyList()
        }

        cursor.requireEnd("DECLARATIONS")
        return DecodedDeclarations(interfaces, classes, enums, namespaces, exportDecls, reExports, functionTables)
    }

    private fun countDecl(counter: IntArray, limits: DynamoBytecodeLimits) {
        if (++counter[0] > limits.maxDeclarations) {
            throw DynamoBytecodeException("Declaration count exceeds maxDeclarations ${limits.maxDeclarations}")
        }
    }

    private fun fnAt(fnTable: DecodedFunctions, idx: Int): DynamoFunctionDecl {
        if (idx !in fnTable.functions.indices) {
            throw DynamoBytecodeException("Function index $idx out of bounds 0 until ${fnTable.functions.size}")
        }
        return fnTable.functions[idx]
    }

    private fun readInterfaceDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        span: DynamoSourceSpan?,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray
    ): DynamoInterfaceDecl {
        countDecl(declCounter, limits)
        val name = pools.stringAt(cursor.readVarUInt())
        val packageName = pools.stringAt(cursor.readVarUInt())
        val superInterfaces = readStringList(cursor, pools, limits.maxDeclarations, "superInterfaces")
        val methodCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "interface.methods")
        val methods = ArrayList<DynamoMethodDecl>(methodCount)
        for (i in 0 until methodCount) {
            methods.add(readMethodDecl(cursor, pools, fnTable, limits, declCounter))
        }
        val constants = readAnyMap(cursor, pools, limits, 0)
        val annotations = readAnnotations(cursor, pools, limits)
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())
        val isExported = readBoolByte(cursor, "interface.isExported")
        val typeParameters = readStringList(cursor, pools, limits.maxDeclarations, "interface.typeParameters")
        val propCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 8, "interface.properties")
        val properties = ArrayList<DynamoFieldDecl>(propCount)
        for (i in 0 until propCount) {
            properties.add(readFieldDecl(cursor, pools, limits, declCounter))
        }
        val reflection = readNullableReflection(cursor, pools, limits)
        val docComment = pools.nullableStringAt(cursor.readVarUInt())
        return DynamoInterfaceDecl(
            name = name,
            packageName = packageName,
            superInterfaces = superInterfaces,
            methods = methods,
            constants = constants,
            annotations = annotations,
            sourceSpan = span,
            visibility = visibility,
            isExported = isExported,
            typeParameters = typeParameters,
            properties = properties,
            reflection = reflection,
            docComment = docComment
        )
    }

    private fun readClassDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        debug: DecodedClassDebug?,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray,
        depth: Int
    ): DynamoClassDecl {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Nested class depth exceeded ${limits.maxTypeNestingDepth}")
        }
        countDecl(declCounter, limits)
        val name = pools.stringAt(cursor.readVarUInt())
        val packageName = pools.stringAt(cursor.readVarUInt())
        val superClass = pools.nullableStringAt(cursor.readVarUInt())
        val interfaces = readStringList(cursor, pools, limits.maxDeclarations, "class.interfaces")
        val modifiers = DynamoBytecodeFormat.modifierMaskFromWire(cursor.readVarUInt())
        val typeParameters = readStringList(cursor, pools, limits.maxDeclarations, "class.typeParameters")

        val fieldCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 8, "class.fields")
        val fields = ArrayList<DynamoFieldDecl>(fieldCount)
        for (i in 0 until fieldCount) fields.add(readFieldDecl(cursor, pools, limits, declCounter))

        val sFieldCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 8, "class.staticFields")
        val staticFields = ArrayList<DynamoFieldDecl>(sFieldCount)
        for (i in 0 until sFieldCount) staticFields.add(readFieldDecl(cursor, pools, limits, declCounter))

        val ctorCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 4, "class.constructors")
        val constructors = ArrayList<DynamoConstructorDecl>(ctorCount)
        for (i in 0 until ctorCount) constructors.add(readConstructorDecl(cursor, pools, fnTable, limits, declCounter))

        val methodCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "class.methods")
        val methods = ArrayList<DynamoMethodDecl>(methodCount)
        for (i in 0 until methodCount) methods.add(readMethodDecl(cursor, pools, fnTable, limits, declCounter))

        val sMethodCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "class.staticMethods")
        val staticMethods = ArrayList<DynamoMethodDecl>(sMethodCount)
        for (i in 0 until sMethodCount) staticMethods.add(readMethodDecl(cursor, pools, fnTable, limits, declCounter))

        val constants = readAnyMap(cursor, pools, limits, 0)
        val annotations = readAnnotations(cursor, pools, limits)
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())
        val isExported = readBoolByte(cursor, "class.isExported")
        val traits = readStringList(cursor, pools, limits.maxDeclarations, "class.traits")

        val nestedCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 10, "class.nestedClasses")
        if (debug != null && debug.nested.size != nestedCount) {
            throw DynamoBytecodeException("DEBUG_INFO nestedClass count mismatch for '$name'")
        }
        val nestedClasses = ArrayList<DynamoClassDecl>(nestedCount)
        for (i in 0 until nestedCount) {
            nestedClasses.add(
                readClassDecl(cursor, pools, fnTable, debug?.nested?.get(i), limits, declCounter, depth + 1)
            )
        }
        val reflection = readNullableReflection(cursor, pools, limits)
        val docComment = pools.nullableStringAt(cursor.readVarUInt())
        return DynamoClassDecl(
            name = name,
            packageName = packageName,
            superClass = superClass,
            interfaces = interfaces,
            modifiers = modifiers,
            typeParameters = typeParameters,
            fields = fields,
            staticFields = staticFields,
            constructors = constructors,
            methods = methods,
            staticMethods = staticMethods,
            constants = constants,
            annotations = annotations,
            sourceSpan = debug?.span,
            visibility = visibility,
            isExported = isExported,
            traits = traits,
            nestedClasses = nestedClasses,
            reflection = reflection,
            docComment = docComment
        )
    }

    private fun readEnumDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        span: DynamoSourceSpan?,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray
    ): DynamoEnumDecl {
        countDecl(declCounter, limits)
        val name = pools.stringAt(cursor.readVarUInt())
        val packageName = pools.stringAt(cursor.readVarUInt())
        val encBacking = cursor.readVarUInt()
        val backingType = if (encBacking == 0) null else pools.typeAt(encBacking - 1)
        val interfaces = readStringList(cursor, pools, limits.maxDeclarations, "enum.interfaces")

        val entryCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 2, "enum.entries")
        val entries = ArrayList<DynamoEnumEntryDecl>(entryCount)
        for (i in 0 until entryCount) {
            val eName = pools.stringAt(cursor.readVarUInt())
            val eVal = readAnyValue(cursor, pools, limits, 0)
            entries.add(DynamoEnumEntryDecl(eName, eVal))
        }

        val methodCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "enum.methods")
        val methods = ArrayList<DynamoMethodDecl>(methodCount)
        for (i in 0 until methodCount) methods.add(readMethodDecl(cursor, pools, fnTable, limits, declCounter))

        val sMethodCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 5, "enum.staticMethods")
        val staticMethods = ArrayList<DynamoMethodDecl>(sMethodCount)
        for (i in 0 until sMethodCount) staticMethods.add(readMethodDecl(cursor, pools, fnTable, limits, declCounter))

        val constants = readAnyMap(cursor, pools, limits, 0)
        val annotations = readAnnotations(cursor, pools, limits)
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())
        val isExported = readBoolByte(cursor, "enum.isExported")
        val reflection = readNullableReflection(cursor, pools, limits)
        val docComment = pools.nullableStringAt(cursor.readVarUInt())
        return DynamoEnumDecl(
            name = name,
            packageName = packageName,
            backingType = backingType,
            interfaces = interfaces,
            entries = entries,
            methods = methods,
            staticMethods = staticMethods,
            constants = constants,
            annotations = annotations,
            sourceSpan = span,
            visibility = visibility,
            isExported = isExported,
            reflection = reflection,
            docComment = docComment
        )
    }

    private fun readNamespaceDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        debug: DecodedNamespaceDebug?,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray,
        depth: Int
    ): DynamoNamespaceDecl {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Nested namespace depth exceeded ${limits.maxTypeNestingDepth}")
        }
        countDecl(declCounter, limits)
        val name = pools.stringAt(cursor.readVarUInt())
        val canonicalName = pools.stringAt(cursor.readVarUInt())
        val originalName = pools.stringAt(cursor.readVarUInt())

        val fnCount = cursor.readCount(limits.maxFunctions, minElementBytes = 1, "namespace.functions")
        val functions = ArrayList<DynamoFunctionDecl>(fnCount)
        for (i in 0 until fnCount) {
            functions.add(fnAt(fnTable, cursor.readVarUInt()))
        }

        val ifaceCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 6, "namespace.interfaces")
        if (debug != null && debug.ifaceSpans.size != ifaceCount) {
            throw DynamoBytecodeException("DEBUG_INFO namespace interface count mismatch")
        }
        val interfaces = ArrayList<DynamoInterfaceDecl>(ifaceCount)
        for (i in 0 until ifaceCount) {
            interfaces.add(readInterfaceDecl(cursor, pools, fnTable, debug?.ifaceSpans?.get(i), limits, declCounter))
        }

        val clsCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 10, "namespace.classes")
        if (debug != null && debug.classDebugs.size != clsCount) {
            throw DynamoBytecodeException("DEBUG_INFO namespace class count mismatch")
        }
        val classes = ArrayList<DynamoClassDecl>(clsCount)
        for (i in 0 until clsCount) {
            classes.add(readClassDecl(cursor, pools, fnTable, debug?.classDebugs?.get(i), limits, declCounter, 0))
        }

        val enumCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 8, "namespace.enums")
        if (debug != null && debug.enumSpans.size != enumCount) {
            throw DynamoBytecodeException("DEBUG_INFO namespace enum count mismatch")
        }
        val enums = ArrayList<DynamoEnumDecl>(enumCount)
        for (i in 0 until enumCount) {
            enums.add(readEnumDecl(cursor, pools, fnTable, debug?.enumSpans?.get(i), limits, declCounter))
        }

        val subCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 10, "namespace.namespaces")
        if (debug != null && debug.subDebugs.size != subCount) {
            throw DynamoBytecodeException("DEBUG_INFO nested namespace count mismatch")
        }
        val namespaces = ArrayList<DynamoNamespaceDecl>(subCount)
        for (i in 0 until subCount) {
            namespaces.add(readNamespaceDecl(cursor, pools, fnTable, debug?.subDebugs?.get(i), limits, declCounter, depth + 1))
        }

        val constants = readAnyMap(cursor, pools, limits, 0)
        val propCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 8, "namespace.properties")
        val properties = ArrayList<DynamoFieldDecl>(propCount)
        for (i in 0 until propCount) properties.add(readFieldDecl(cursor, pools, limits, declCounter))

        val expCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 4, "namespace.exports")
        val exports = ArrayList<DynamoExportDecl>(expCount)
        for (i in 0 until expCount) {
            val exportedName = pools.stringAt(cursor.readVarUInt())
            val localSymbolName = pools.stringAt(cursor.readVarUInt())
            val kind = DynamoBytecodeFormat.exportKindFromWire(cursor.readU8())
            val isDefault = readBoolByte(cursor, "ns.export.isDefault")
            exports.add(DynamoExportDecl(exportedName, localSymbolName, kind, isDefault))
        }

        val reExpCount = cursor.readCount(limits.maxDeclarations, minElementBytes = 4, "namespace.reExports")
        val reExports = ArrayList<DynamoReExportDecl>(reExpCount)
        for (i in 0 until reExpCount) {
            val fromModule = pools.stringAt(cursor.readVarUInt())
            val exportedName = pools.nullableStringAt(cursor.readVarUInt())
            val localName = pools.nullableStringAt(cursor.readVarUInt())
            val isWildcard = readBoolByte(cursor, "ns.reExport.isWildcard")
            reExports.add(DynamoReExportDecl(fromModule, exportedName, localName, isWildcard))
        }
        val docComment = pools.nullableStringAt(cursor.readVarUInt())
        return DynamoNamespaceDecl(
            name = name,
            canonicalName = canonicalName,
            originalName = originalName,
            namespaces = namespaces,
            classes = classes,
            interfaces = interfaces,
            enums = enums,
            functions = functions,
            constants = constants,
            properties = properties,
            exports = exports,
            reExports = reExports,
            docComment = docComment,
            sourceSpan = debug?.span
        )
    }

    private fun readFieldDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray
    ): DynamoFieldDecl {
        countDecl(declCounter, limits)
        val name = pools.stringAt(cursor.readVarUInt())
        val type = pools.typeAt(cursor.readVarUInt())
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())
        val modifiers = DynamoBytecodeFormat.modifierMaskFromWire(cursor.readVarUInt())
        val initialValue = readAnyValue(cursor, pools, limits, 0)
        val hasExplicitInitializer = readBoolByte(cursor, "field.hasExplicitInitializer")
        val getterFunctionId = pools.nullableStringAt(cursor.readVarUInt())
        val setterFunctionId = pools.nullableStringAt(cursor.readVarUInt())
        val annotations = readAnnotations(cursor, pools, limits)
        val isOptional = readBoolByte(cursor, "field.isOptional")
        val reflection = readNullableReflection(cursor, pools, limits)
        val docComment = pools.nullableStringAt(cursor.readVarUInt())
        return DynamoFieldDecl(
            name = name,
            type = type,
            visibility = visibility,
            modifiers = modifiers,
            initialValue = initialValue,
            hasExplicitInitializer = hasExplicitInitializer,
            getterFunctionId = getterFunctionId,
            setterFunctionId = setterFunctionId,
            annotations = annotations,
            isOptional = isOptional,
            reflection = reflection,
            docComment = docComment
        )
    }

    private fun readConstructorDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray
    ): DynamoConstructorDecl {
        countDecl(declCounter, limits)
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())
        val fn = fnAt(fnTable, cursor.readVarUInt())
        val superArgCount = cursor.readVarUInt()
        val annotations = readAnnotations(cursor, pools, limits)
        return DynamoConstructorDecl(visibility, fn, superArgCount, annotations)
    }

    private fun readMethodDecl(
        cursor: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        limits: DynamoBytecodeLimits,
        declCounter: IntArray
    ): DynamoMethodDecl {
        countDecl(declCounter, limits)
        val name = pools.stringAt(cursor.readVarUInt())
        val visibility = DynamoBytecodeFormat.visibilityFromWire(cursor.readU8())
        val modifiers = DynamoBytecodeFormat.modifierMaskFromWire(cursor.readVarUInt())
        val fn = fnAt(fnTable, cursor.readVarUInt())
        val annotations = readAnnotations(cursor, pools, limits)
        return DynamoMethodDecl(name, visibility, modifiers, fn, annotations)
    }

    private fun decodeModuleHeaderSection(
        section: ByteCursor,
        pools: DecodedPools,
        fnTable: DecodedFunctions,
        decls: DecodedDeclarations,
        sourceFile: String,
        limits: DynamoBytecodeLimits
    ): DynamoModule {
        val name = pools.stringAt(section.readVarUInt())
        val packageName = pools.stringAt(section.readVarUInt())
        val sourceLanguage = pools.nullableStringAt(section.readVarUInt())
        val moduleFormat = pools.nullableStringAt(section.readVarUInt())
        val defaultHooksFactoryFqn = pools.nullableStringAt(section.readVarUInt())
        val reflectionMetadata = readNullableReflection(section, pools, limits)
        val constants = readAnyMap(section, pools, limits, 0)
        val exports = readStringList(section, pools, limits.maxDeclarations, "module.exports")
        val metadata = readStringMap(section, pools, limits.maxPoolEntries, "module.metadata")

        val rxCount = section.readCount(limits.maxPoolEntries, minElementBytes = 1, "module.compiledRegexPool")
        val compiledRegexPool = ArrayList<DynamoRegexDescriptor>(rxCount)
        for (i in 0 until rxCount) compiledRegexPool.add(pools.regexAt(section.readVarUInt()))

        val ftCount = section.readCount(limits.maxPoolEntries, minElementBytes = 1, "module.formatTemplatePool")
        val formatTemplatePool = ArrayList<DynamoFormatTemplateDescriptor>(ftCount)
        for (i in 0 until ftCount) formatTemplatePool.add(pools.formatTemplateAt(section.readVarUInt()))

        val blobCount = section.readCount(limits.maxPoolEntries, minElementBytes = 1, "module.byteBlobs")
        val byteBlobs = ArrayList<ByteArray>(blobCount)
        for (i in 0 until blobCount) byteBlobs.add(pools.blobAt(section.readVarUInt()))

        val artCount = section.readCount(limits.maxPoolEntries, minElementBytes = 1, "module.precompiledArtifactPool")
        val precompiledArtifactPool = ArrayList<DynamoPrecompiledArtifactDescriptor>(artCount)
        for (i in 0 until artCount) precompiledArtifactPool.add(pools.artifactAt(section.readVarUInt()))

        section.requireEnd("MODULE_HEADER")

        val topLevelInit = if (fnTable.topLevelInitIdx >= 0) fnTable.functions[fnTable.topLevelInitIdx] else null
        val functions = fnTable.moduleFnIndices.map { fnTable.functions[it] }

        return DynamoModule(
            name = name,
            packageName = packageName,
            sourceFile = sourceFile,
            classes = decls.classes,
            interfaces = decls.interfaces,
            enums = decls.enums,
            functions = functions,
            topLevelInit = topLevelInit,
            constants = constants,
            exports = exports,
            metadata = metadata,
            namespaces = decls.namespaces,
            exportDecls = decls.exportDecls,
            reExports = decls.reExports,
            sourceLanguage = sourceLanguage,
            moduleFormat = moduleFormat,
            reflectionMetadata = reflectionMetadata,
            defaultHooksFactoryFqn = defaultHooksFactoryFqn,
            compiledRegexPool = compiledRegexPool,
            formatTemplatePool = formatTemplatePool,
            byteBlobs = byteBlobs,
            precompiledArtifactPool = precompiledArtifactPool,
            functionTables = decls.functionTables
        )
    }

    private fun readStringList(
        cursor: ByteCursor,
        pools: DecodedPools,
        maxCount: Int,
        label: String
    ): List<String> {
        val count = cursor.readCount(maxCount, minElementBytes = 1, label)
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            out.add(pools.stringAt(cursor.readVarUInt()))
        }
        return out
    }

    private fun readStringMap(
        cursor: ByteCursor,
        pools: DecodedPools,
        maxCount: Int,
        label: String
    ): Map<String, String> {
        val count = cursor.readCount(maxCount, minElementBytes = 2, label)
        val out = LinkedHashMap<String, String>(count)
        for (i in 0 until count) {
            val k = pools.stringAt(cursor.readVarUInt())
            val v = pools.stringAt(cursor.readVarUInt())
            out[k] = v
        }
        return out
    }

    private fun readNullableReflection(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits
    ): DynamoReflectionMetadata? {
        if (!readBoolByte(cursor, "hasReflection")) return null
        val originalName = pools.stringAt(cursor.readVarUInt())
        val canonicalName = pools.stringAt(cursor.readVarUInt())
        val originalNamespace = pools.stringAt(cursor.readVarUInt())
        val originalQualifiedName = pools.stringAt(cursor.readVarUInt())
        val docComment = pools.nullableStringAt(cursor.readVarUInt())
        val sourceLanguage = pools.nullableStringAt(cursor.readVarUInt())
        val attributes = readStringMap(cursor, pools, limits.maxPoolEntries, "reflection.attributes")
        return DynamoReflectionMetadata(
            originalName = originalName,
            canonicalName = canonicalName,
            originalNamespace = originalNamespace,
            originalQualifiedName = originalQualifiedName,
            docComment = docComment,
            sourceLanguage = sourceLanguage,
            attributes = attributes
        )
    }

    private fun readAnnotations(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits
    ): List<DynamoAnnotation> {
        val count = cursor.readCount(limits.maxDeclarations, minElementBytes = 2, "annotations")
        val out = ArrayList<DynamoAnnotation>(count)
        for (i in 0 until count) {
            val fqn = pools.stringAt(cursor.readVarUInt())
            val args = readAnyMap(cursor, pools, limits, 0)
            out.add(DynamoAnnotation(fqn, args))
        }
        return out
    }

    private fun readAnyMap(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits,
        depth: Int
    ): Map<String, Any?> {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Constant map nesting depth exceeded ${limits.maxTypeNestingDepth}")
        }
        val count = cursor.readCount(limits.maxPoolEntries, minElementBytes = 2, "anyMap")
        val map = LinkedHashMap<String, Any?>(count)
        for (i in 0 until count) {
            val k = pools.stringAt(cursor.readVarUInt())
            val v = readAnyValue(cursor, pools, limits, depth + 1)
            map[k] = v
        }
        return map
    }

    private fun readAnyValue(
        cursor: ByteCursor,
        pools: DecodedPools,
        limits: DynamoBytecodeLimits,
        depth: Int
    ): Any? {
        if (depth > limits.maxTypeNestingDepth) {
            throw DynamoBytecodeException("Constant value nesting depth exceeded ${limits.maxTypeNestingDepth}")
        }
        return when (val tag = cursor.readU8()) {
            DynamoBytecodeFormat.ANY_NULL -> null
            DynamoBytecodeFormat.ANY_BOOLEAN -> readBoolByte(cursor, "any.boolean")
            DynamoBytecodeFormat.ANY_BYTE -> cursor.readU8().toByte()
            DynamoBytecodeFormat.ANY_SHORT -> cursor.readVarSInt().toShort()
            DynamoBytecodeFormat.ANY_INT -> cursor.readVarSInt()
            DynamoBytecodeFormat.ANY_LONG -> cursor.readVarSLong()
            DynamoBytecodeFormat.ANY_FLOAT -> Float.fromBits(cursor.readU32LE())
            DynamoBytecodeFormat.ANY_DOUBLE -> Double.fromBits(cursor.readU64LE())
            DynamoBytecodeFormat.ANY_STRING -> pools.stringAt(cursor.readVarUInt())
            DynamoBytecodeFormat.ANY_BYTES -> pools.blobAt(cursor.readVarUInt())
            DynamoBytecodeFormat.ANY_ANNOTATION -> {
                val fqn = pools.stringAt(cursor.readVarUInt())
                val args = readAnyMap(cursor, pools, limits, depth + 1)
                DynamoAnnotation(fqn, args)
            }
            DynamoBytecodeFormat.ANY_LIST -> {
                val count = cursor.readCount(limits.maxPoolEntries, minElementBytes = 1, "any.list")
                val list = ArrayList<Any?>(count)
                for (i in 0 until count) {
                    list.add(readAnyValue(cursor, pools, limits, depth + 1))
                }
                list
            }
            DynamoBytecodeFormat.ANY_MAP -> {
                val count = cursor.readCount(limits.maxPoolEntries, minElementBytes = 2, "any.map")
                val map = LinkedHashMap<Any?, Any?>(count)
                for (i in 0 until count) {
                    val k = readAnyValue(cursor, pools, limits, depth + 1)
                    val v = readAnyValue(cursor, pools, limits, depth + 1)
                    map[k] = v
                }
                map
            }
            DynamoBytecodeFormat.ANY_CHAR -> {
                val code = cursor.readVarUInt()
                if (code !in Char.MIN_VALUE.code..Char.MAX_VALUE.code) {
                    throw DynamoBytecodeException("Invalid Char code: $code")
                }
                code.toChar()
            }
            DynamoBytecodeFormat.ANY_UNIT -> Unit
            DynamoBytecodeFormat.ANY_FALLBACK_STRING -> pools.stringAt(cursor.readVarUInt())
            else -> throw DynamoBytecodeException("Unknown constant value tag: $tag")
        }
    }

    private fun readBoolByte(cursor: ByteCursor, label: String): Boolean = when (val b = cursor.readU8()) {
        0 -> false
        1 -> true
        else -> throw DynamoBytecodeException("Invalid boolean byte $b for $label")
    }

    private class ByteCursor(
        private val data: ByteArray,
        private var pos: Int,
        private val end: Int
    ) {
        val remaining: Int
            get() = end - pos

        private fun requireBytes(count: Int) {
            if (count < 0 || pos > end - count) {
                throw DynamoBytecodeException(
                    "Unexpected end of bytecode stream: needed $count bytes, remaining=$remaining"
                )
            }
        }

        fun subCursor(length: Int): ByteCursor {
            requireBytes(length)
            val slice = ByteCursor(data, pos, pos + length)
            pos += length
            return slice
        }

        fun requireEnd(sectionName: String) {
            if (pos != end) {
                throw DynamoBytecodeException("Trailing $remaining bytes at end of $sectionName section")
            }
        }

        fun readU8(): Int {
            requireBytes(1)
            return data[pos++].toInt() and 0xFF
        }

        fun readU16LE(): Int {
            requireBytes(2)
            val b0 = data[pos++].toInt() and 0xFF
            val b1 = data[pos++].toInt() and 0xFF
            return b0 or (b1 shl 8)
        }

        fun readU32LE(): Int {
            requireBytes(4)
            val b0 = data[pos++].toInt() and 0xFF
            val b1 = data[pos++].toInt() and 0xFF
            val b2 = data[pos++].toInt() and 0xFF
            val b3 = data[pos++].toInt() and 0xFF
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readU64LE(): Long {
            requireBytes(8)
            var res = 0L
            for (shift in 0 until 64 step 8) {
                res = res or ((data[pos++].toLong() and 0xFFL) shl shift)
            }
            return res
        }

        fun readVarUInt(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val b = readU8()
                if (shift == 28 && (b and 0xF0) != 0) {
                    throw DynamoBytecodeException("Malformed 32-bit varint (overflow)")
                }
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                if (shift >= 35) {
                    throw DynamoBytecodeException("Malformed 32-bit varint (too many bytes)")
                }
            }
        }

        fun readVarSInt(): Int {
            val raw = readVarUInt()
            return (raw ushr 1) xor -(raw and 1)
        }

        fun readVarULong(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = readU8()
                if (shift == 63 && (b and 0xFE) != 0) {
                    throw DynamoBytecodeException("Malformed 64-bit varint (overflow)")
                }
                result = result or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                if (shift >= 70) {
                    throw DynamoBytecodeException("Malformed 64-bit varint (too many bytes)")
                }
            }
        }

        fun readVarSLong(): Long {
            val raw = readVarULong()
            return (raw ushr 1) xor -(raw and 1L)
        }

        fun readCount(maxLimit: Int, minElementBytes: Int, label: String): Int {
            val count = readVarUInt()
            if (count < 0 || count > maxLimit) {
                throw DynamoBytecodeException("Count $count for $label exceeds limit $maxLimit")
            }
            if (minElementBytes > 0 && count.toLong() * minElementBytes.toLong() > remaining.toLong()) {
                throw DynamoBytecodeException(
                    "Count $count for $label exceeds remaining section bytes ($remaining)"
                )
            }
            return count
        }

        fun readExactBytes(len: Int): ByteArray {
            requireBytes(len)
            val copy = data.copyOfRange(pos, pos + len)
            pos += len
            return copy
        }

        fun readUtf8(len: Int): String {
            requireBytes(len)
            val start = pos
            val endIdx = pos + len
            pos = endIdx
            return try {
                data.decodeToString(startIndex = start, endIndex = endIdx, throwOnInvalidSequence = true)
            } catch (e: CharacterCodingException) {
                throw DynamoBytecodeException("Invalid UTF-8 sequence in bytecode stream", e)
            }
        }
    }
}
