package com.nexustools.jitdynamo.bytecode

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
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
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Deterministic `.dynbc` v1.0 portable bytecode encoder for [DynamoModule] and [DynamoFunctionDecl].
 */
object DynamoBytecodeWriter {
    fun writeModule(
        module: DynamoModule,
        options: DynamoBytecodeOptions = DynamoBytecodeOptions()
    ): ByteArray {
        val state = EncoderState()
        val fnTable = ArrayList<DynamoFunctionDecl>()

        fun registerFn(fn: DynamoFunctionDecl): Int {
            val idx = fnTable.size
            fnTable.add(fn)
            state.internFunction(fn)
            return idx
        }

        // Intern module header (excluding sourceFile which lives in DEBUG_INFO)
        state.internString(module.name)
        state.internString(module.packageName)
        module.sourceLanguage?.let(state::internString)
        module.moduleFormat?.let(state::internString)
        module.defaultHooksFactoryFqn?.let(state::internString)
        module.reflectionMetadata?.let(state::internReflection)
        state.internSortedAnyMap(module.constants)
        for (exp in module.exports) state.internString(exp)
        state.internSortedStringMap(module.metadata)
        val modRegexIds = IntArray(module.compiledRegexPool.size) { state.internRegex(module.compiledRegexPool[it]) }
        val modFormatIds = IntArray(module.formatTemplatePool.size) { state.internFormatTemplate(module.formatTemplatePool[it]) }
        val modBlobIds = IntArray(module.byteBlobs.size) { state.internBlob(module.byteBlobs[it]) }
        val modArtifactIds = IntArray(module.precompiledArtifactPool.size) {
            state.internArtifact(module.precompiledArtifactPool[it])
        }

        val topInitIdx = module.topLevelInit?.let(::registerFn) ?: -1
        val modFnIndices = IntArray(module.functions.size) { registerFn(module.functions[it]) }

        // Intern declarations in deterministic order
        for (iface in module.interfaces) {
            state.internInterface(iface, ::registerFn)
        }
        for (cls in module.classes) {
            state.internClass(cls, ::registerFn)
        }
        for (en in module.enums) {
            state.internEnum(en, ::registerFn)
        }
        for (ns in module.namespaces) {
            state.internNamespace(ns, ::registerFn)
        }
        for (exp in module.exportDecls) {
            state.internString(exp.exportedName)
            state.internString(exp.localSymbolName)
        }
        for (reExp in module.reExports) {
            state.internString(reExp.fromModule)
            reExp.exportedName?.let(state::internString)
            reExp.localName?.let(state::internString)
        }
        for (tbl in module.functionTables) {
            state.internString(tbl.name)
            for (fnId in tbl.functionIds) state.internString(fnId)
        }

        // Build sections
        val sections = ArrayList<Pair<Int, ByteArray>>(11)
        sections.add(DynamoBytecodeFormat.SECTION_STRINGS to buildStringsSection(state.strings))
        sections.add(DynamoBytecodeFormat.SECTION_SYMBOLS to buildSymbolsSection(state.symbolStringIds))
        sections.add(DynamoBytecodeFormat.SECTION_TYPES to buildTypesSection(state.typeRecords))
        sections.add(DynamoBytecodeFormat.SECTION_BYTE_BLOBS to buildBlobsSection(state.blobs))
        sections.add(DynamoBytecodeFormat.SECTION_REGEXES to buildRegexesSection(state))
        sections.add(DynamoBytecodeFormat.SECTION_FORMAT_TEMPLATES to buildFormatTemplatesSection(state))
        sections.add(DynamoBytecodeFormat.SECTION_PRECOMPILED_ARTIFACTS to buildArtifactsSection(state))
        sections.add(
            DynamoBytecodeFormat.SECTION_MODULE_HEADER to buildModuleHeaderSection(
                module = module,
                state = state,
                regexIds = modRegexIds,
                formatIds = modFormatIds,
                blobIds = modBlobIds,
                artifactIds = modArtifactIds
            )
        )
        sections.add(DynamoBytecodeFormat.SECTION_DECLARATIONS to buildDeclarationsSection(module, state))
        sections.add(DynamoBytecodeFormat.SECTION_FUNCTIONS to buildFunctionsSection(topInitIdx, modFnIndices, fnTable, state))
        if (options.includeDebugInfo) {
            sections.add(DynamoBytecodeFormat.SECTION_DEBUG_INFO to buildModuleDebugInfoSection(module, fnTable))
        }

        val flags = computeFlags(options, isSingleFunction = false)
        return assembleContainer(flags, sections)
    }

    fun writeFunction(
        fn: DynamoFunctionDecl,
        options: DynamoBytecodeOptions = DynamoBytecodeOptions()
    ): ByteArray {
        val state = EncoderState()
        state.internFunction(fn)
        val fnTable = listOf(fn)

        val sections = ArrayList<Pair<Int, ByteArray>>(9)
        sections.add(DynamoBytecodeFormat.SECTION_STRINGS to buildStringsSection(state.strings))
        sections.add(DynamoBytecodeFormat.SECTION_SYMBOLS to buildSymbolsSection(state.symbolStringIds))
        sections.add(DynamoBytecodeFormat.SECTION_TYPES to buildTypesSection(state.typeRecords))
        sections.add(DynamoBytecodeFormat.SECTION_BYTE_BLOBS to buildBlobsSection(state.blobs))
        sections.add(DynamoBytecodeFormat.SECTION_REGEXES to buildRegexesSection(state))
        sections.add(DynamoBytecodeFormat.SECTION_FORMAT_TEMPLATES to buildFormatTemplatesSection(state))
        sections.add(DynamoBytecodeFormat.SECTION_PRECOMPILED_ARTIFACTS to buildArtifactsSection(state))
        sections.add(DynamoBytecodeFormat.SECTION_FUNCTIONS to buildFunctionsSection(-1, intArrayOf(0), fnTable, state))
        if (options.includeDebugInfo) {
            sections.add(DynamoBytecodeFormat.SECTION_DEBUG_INFO to buildFunctionDebugInfoSection(fnTable))
        }

        val flags = computeFlags(options, isSingleFunction = true)
        return assembleContainer(flags, sections)
    }

    private fun computeFlags(options: DynamoBytecodeOptions, isSingleFunction: Boolean): Int {
        val reservedMask = DynamoBytecodeFormat.FLAG_HAS_DEBUG_INFO or DynamoBytecodeFormat.FLAG_SINGLE_FUNCTION
        var flags = options.featureFlags and reservedMask.inv()
        if (options.includeDebugInfo) flags = flags or DynamoBytecodeFormat.FLAG_HAS_DEBUG_INFO
        if (isSingleFunction) flags = flags or DynamoBytecodeFormat.FLAG_SINGLE_FUNCTION
        return flags
    }

    private fun assembleContainer(flags: Int, sections: List<Pair<Int, ByteArray>>): ByteArray {
        var totalSize = 16
        for ((_, payload) in sections) {
            totalSize += 5 + payload.size
        }
        val out = ByteBufferWriter(totalSize)
        out.writeU8(DynamoBytecodeFormat.MAGIC_0)
        out.writeU8(DynamoBytecodeFormat.MAGIC_1)
        out.writeU8(DynamoBytecodeFormat.MAGIC_2)
        out.writeU8(DynamoBytecodeFormat.MAGIC_3)
        out.writeU16LE(DynamoBytecodeFormat.VERSION_MAJOR)
        out.writeU16LE(DynamoBytecodeFormat.VERSION_MINOR)
        out.writeU32LE(flags)
        out.writeU32LE(sections.size)
        for ((sectionId, payload) in sections) {
            out.writeU8(sectionId)
            out.writeU32LE(payload.size)
            out.writeRawBytes(payload)
        }
        return out.toByteArray()
    }

    private fun buildStringsSection(strings: List<String>): ByteArray {
        val out = ByteBufferWriter(64 + strings.size * 16)
        out.writeVarUInt(strings.size)
        for (s in strings) {
            val utf8 = s.encodeToByteArray()
            out.writeVarUInt(utf8.size)
            out.writeRawBytes(utf8)
        }
        return out.toByteArray()
    }

    private fun buildSymbolsSection(symbolStringIds: List<Int>): ByteArray {
        val out = ByteBufferWriter(16 + symbolStringIds.size * 2)
        out.writeVarUInt(symbolStringIds.size)
        for (strId in symbolStringIds) {
            out.writeVarUInt(strId)
        }
        return out.toByteArray()
    }

    private fun buildTypesSection(typeRecords: List<TypeRecord>): ByteArray {
        val out = ByteBufferWriter(32 + typeRecords.size * 4)
        out.writeVarUInt(typeRecords.size)
        for (rec in typeRecords) {
            out.writeU8(rec.tag)
            when (rec.tag) {
                DynamoBytecodeFormat.TYPE_REF -> out.writeVarUInt(rec.strId)
                DynamoBytecodeFormat.TYPE_GENERIC_REF -> {
                    out.writeVarUInt(rec.strId)
                    out.writeVarUInt(rec.typeIds.size)
                    for (t in rec.typeIds) out.writeVarUInt(t)
                }
                DynamoBytecodeFormat.TYPE_UNION,
                DynamoBytecodeFormat.TYPE_TUPLE -> {
                    out.writeVarUInt(rec.typeIds.size)
                    for (t in rec.typeIds) out.writeVarUInt(t)
                }
                DynamoBytecodeFormat.TYPE_ARRAY_OF,
                DynamoBytecodeFormat.TYPE_NULLABLE,
                DynamoBytecodeFormat.TYPE_BY_REF -> {
                    out.writeVarUInt(rec.typeIds[0])
                }
                DynamoBytecodeFormat.TYPE_MAP_OF -> {
                    out.writeVarUInt(rec.typeIds[0])
                    out.writeVarUInt(rec.typeIds[1])
                }
                DynamoBytecodeFormat.TYPE_TYPE_VAR -> {
                    out.writeVarUInt(rec.strId)
                    out.writeVarUInt(rec.typeIds.size)
                    for (t in rec.typeIds) out.writeVarUInt(t)
                }
                DynamoBytecodeFormat.TYPE_FUNCTION_TYPE -> {
                    out.writeU8(if (rec.flag) 1 else 0)
                    out.writeVarUInt(rec.typeIds.size - 1)
                    for (i in 0 until rec.typeIds.size - 1) {
                        out.writeVarUInt(rec.typeIds[i])
                    }
                    out.writeVarUInt(rec.typeIds[rec.typeIds.size - 1])
                }
            }
        }
        return out.toByteArray()
    }

    private fun buildBlobsSection(blobs: List<ByteArray>): ByteArray {
        val out = ByteBufferWriter(32 + blobs.size * 16)
        out.writeVarUInt(blobs.size)
        for (b in blobs) {
            out.writeVarUInt(b.size)
            out.writeRawBytes(b)
        }
        return out.toByteArray()
    }

    private fun buildRegexesSection(state: EncoderState): ByteArray {
        val out = ByteBufferWriter(32 + state.regexes.size * 16)
        out.writeVarUInt(state.regexes.size)
        for (r in state.regexes) {
            out.writeVarUInt(state.stringId(r.pattern))
            out.writeVarUInt(state.stringId(r.flags))
            out.writeU8(DynamoBytecodeFormat.regexDialectToWire(r.dialect))
            out.writeVarUInt(r.delimiter.code)
            out.writeVarUInt(r.namedGroups.size)
            for (key in r.namedGroups.keys.sorted()) {
                out.writeVarUInt(state.stringId(key))
                out.writeVarSInt(r.namedGroups.getValue(key))
            }
        }
        return out.toByteArray()
    }

    private fun buildFormatTemplatesSection(state: EncoderState): ByteArray {
        val out = ByteBufferWriter(32 + state.formatTemplates.size * 12)
        out.writeVarUInt(state.formatTemplates.size)
        for (ft in state.formatTemplates) {
            out.writeU8(DynamoBytecodeFormat.formatTemplateKindToWire(ft.kind))
            out.writeVarUInt(state.stringId(ft.rawPattern))
            out.writeVarUInt(ft.segments.size)
            for (seg in ft.segments) {
                out.writeVarUInt(state.stringId(seg))
            }
        }
        return out.toByteArray()
    }

    private fun buildArtifactsSection(state: EncoderState): ByteArray {
        val out = ByteBufferWriter(32 + state.artifacts.size * 16)
        out.writeVarUInt(state.artifacts.size)
        for (art in state.artifacts) {
            out.writeVarUInt(state.stringId(art.kindTag))
            out.writeVarUInt(state.stringId(art.key))
            writeSortedAnyMap(out, art.payload, state)
            out.writeVarUInt(state.blobId(art.binaryPayload))
        }
        return out.toByteArray()
    }

    private fun buildModuleHeaderSection(
        module: DynamoModule,
        state: EncoderState,
        regexIds: IntArray,
        formatIds: IntArray,
        blobIds: IntArray,
        artifactIds: IntArray
    ): ByteArray {
        val out = ByteBufferWriter(128)
        out.writeVarUInt(state.stringId(module.name))
        out.writeVarUInt(state.stringId(module.packageName))
        writeNullableStringId(out, module.sourceLanguage, state)
        writeNullableStringId(out, module.moduleFormat, state)
        writeNullableStringId(out, module.defaultHooksFactoryFqn, state)
        writeNullableReflection(out, module.reflectionMetadata, state)
        writeSortedAnyMap(out, module.constants, state)
        out.writeVarUInt(module.exports.size)
        for (exp in module.exports) {
            out.writeVarUInt(state.stringId(exp))
        }
        writeSortedStringMap(out, module.metadata, state)
        writeIntArrayAsVarUInts(out, regexIds)
        writeIntArrayAsVarUInts(out, formatIds)
        writeIntArrayAsVarUInts(out, blobIds)
        writeIntArrayAsVarUInts(out, artifactIds)
        return out.toByteArray()
    }

    private fun buildDeclarationsSection(module: DynamoModule, state: EncoderState): ByteArray {
        val out = ByteBufferWriter(128)
        val cursor = IntArray(1)
        if (module.topLevelInit != null) cursor[0]++
        cursor[0] += module.functions.size

        out.writeVarUInt(module.interfaces.size)
        for (iface in module.interfaces) {
            writeInterfaceDecl(out, iface, state, cursor)
        }
        out.writeVarUInt(module.classes.size)
        for (cls in module.classes) {
            writeClassDecl(out, cls, state, cursor)
        }
        out.writeVarUInt(module.enums.size)
        for (en in module.enums) {
            writeEnumDecl(out, en, state, cursor)
        }
        out.writeVarUInt(module.namespaces.size)
        for (ns in module.namespaces) {
            writeNamespaceDecl(out, ns, state, cursor)
        }
        out.writeVarUInt(module.exportDecls.size)
        for (exp in module.exportDecls) {
            out.writeVarUInt(state.stringId(exp.exportedName))
            out.writeVarUInt(state.stringId(exp.localSymbolName))
            out.writeU8(DynamoBytecodeFormat.exportKindToWire(exp.kind))
            out.writeU8(if (exp.isDefault) 1 else 0)
        }
        out.writeVarUInt(module.reExports.size)
        for (reExp in module.reExports) {
            out.writeVarUInt(state.stringId(reExp.fromModule))
            writeNullableStringId(out, reExp.exportedName, state)
            writeNullableStringId(out, reExp.localName, state)
            out.writeU8(if (reExp.isWildcard) 1 else 0)
        }
        if (module.functionTables.isNotEmpty()) {
            out.writeVarUInt(module.functionTables.size)
            for (tbl in module.functionTables) {
                out.writeVarUInt(state.stringId(tbl.name))
                writeStringIdList(out, tbl.functionIds, state)
            }
        }
        return out.toByteArray()
    }

    private fun writeInterfaceDecl(
        out: ByteBufferWriter,
        iface: DynamoInterfaceDecl,
        state: EncoderState,
        fnCursor: IntArray
    ) {
        out.writeVarUInt(state.stringId(iface.name))
        out.writeVarUInt(state.stringId(iface.packageName))
        writeStringIdList(out, iface.superInterfaces, state)
        out.writeVarUInt(iface.methods.size)
        for (m in iface.methods) {
            writeMethodDecl(out, m, state, fnCursor)
        }
        writeSortedAnyMap(out, iface.constants, state)
        writeAnnotations(out, iface.annotations, state)
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(iface.visibility))
        out.writeU8(if (iface.isExported) 1 else 0)
        writeStringIdList(out, iface.typeParameters, state)
        out.writeVarUInt(iface.properties.size)
        for (p in iface.properties) {
            writeFieldDecl(out, p, state)
        }
        writeNullableReflection(out, iface.reflection, state)
        writeNullableStringId(out, iface.docComment, state)
    }

    private fun writeClassDecl(
        out: ByteBufferWriter,
        cls: DynamoClassDecl,
        state: EncoderState,
        fnCursor: IntArray
    ) {
        out.writeVarUInt(state.stringId(cls.name))
        out.writeVarUInt(state.stringId(cls.packageName))
        writeNullableStringId(out, cls.superClass, state)
        writeStringIdList(out, cls.interfaces, state)
        out.writeVarUInt(DynamoBytecodeFormat.modifierMaskToWire(cls.modifiers))
        writeStringIdList(out, cls.typeParameters, state)
        out.writeVarUInt(cls.fields.size)
        for (f in cls.fields) writeFieldDecl(out, f, state)
        out.writeVarUInt(cls.staticFields.size)
        for (sf in cls.staticFields) writeFieldDecl(out, sf, state)
        out.writeVarUInt(cls.constructors.size)
        for (c in cls.constructors) writeConstructorDecl(out, c, state, fnCursor)
        out.writeVarUInt(cls.methods.size)
        for (m in cls.methods) writeMethodDecl(out, m, state, fnCursor)
        out.writeVarUInt(cls.staticMethods.size)
        for (sm in cls.staticMethods) writeMethodDecl(out, sm, state, fnCursor)
        writeSortedAnyMap(out, cls.constants, state)
        writeAnnotations(out, cls.annotations, state)
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(cls.visibility))
        out.writeU8(if (cls.isExported) 1 else 0)
        writeStringIdList(out, cls.traits, state)
        out.writeVarUInt(cls.nestedClasses.size)
        for (nested in cls.nestedClasses) writeClassDecl(out, nested, state, fnCursor)
        writeNullableReflection(out, cls.reflection, state)
        writeNullableStringId(out, cls.docComment, state)
    }

    private fun writeEnumDecl(
        out: ByteBufferWriter,
        en: DynamoEnumDecl,
        state: EncoderState,
        fnCursor: IntArray
    ) {
        out.writeVarUInt(state.stringId(en.name))
        out.writeVarUInt(state.stringId(en.packageName))
        val backingType = en.backingType
        if (backingType == null) {
            out.writeVarUInt(0)
        } else {
            out.writeVarUInt(state.typeId(backingType) + 1)
        }
        writeStringIdList(out, en.interfaces, state)
        out.writeVarUInt(en.entries.size)
        for (entry in en.entries) {
            out.writeVarUInt(state.stringId(entry.name))
            writeAnyValue(out, entry.backingValue, state)
        }
        out.writeVarUInt(en.methods.size)
        for (m in en.methods) writeMethodDecl(out, m, state, fnCursor)
        out.writeVarUInt(en.staticMethods.size)
        for (sm in en.staticMethods) writeMethodDecl(out, sm, state, fnCursor)
        writeSortedAnyMap(out, en.constants, state)
        writeAnnotations(out, en.annotations, state)
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(en.visibility))
        out.writeU8(if (en.isExported) 1 else 0)
        writeNullableReflection(out, en.reflection, state)
        writeNullableStringId(out, en.docComment, state)
    }

    private fun writeNamespaceDecl(
        out: ByteBufferWriter,
        ns: DynamoNamespaceDecl,
        state: EncoderState,
        fnCursor: IntArray
    ) {
        out.writeVarUInt(state.stringId(ns.name))
        out.writeVarUInt(state.stringId(ns.canonicalName))
        out.writeVarUInt(state.stringId(ns.originalName))
        out.writeVarUInt(ns.functions.size)
        for (ignored in ns.functions) {
            out.writeVarUInt(fnCursor[0]++)
        }
        out.writeVarUInt(ns.interfaces.size)
        for (iface in ns.interfaces) writeInterfaceDecl(out, iface, state, fnCursor)
        out.writeVarUInt(ns.classes.size)
        for (cls in ns.classes) writeClassDecl(out, cls, state, fnCursor)
        out.writeVarUInt(ns.enums.size)
        for (en in ns.enums) writeEnumDecl(out, en, state, fnCursor)
        out.writeVarUInt(ns.namespaces.size)
        for (sub in ns.namespaces) writeNamespaceDecl(out, sub, state, fnCursor)
        writeSortedAnyMap(out, ns.constants, state)
        out.writeVarUInt(ns.properties.size)
        for (p in ns.properties) writeFieldDecl(out, p, state)
        out.writeVarUInt(ns.exports.size)
        for (exp in ns.exports) {
            out.writeVarUInt(state.stringId(exp.exportedName))
            out.writeVarUInt(state.stringId(exp.localSymbolName))
            out.writeU8(DynamoBytecodeFormat.exportKindToWire(exp.kind))
            out.writeU8(if (exp.isDefault) 1 else 0)
        }
        out.writeVarUInt(ns.reExports.size)
        for (reExp in ns.reExports) {
            out.writeVarUInt(state.stringId(reExp.fromModule))
            writeNullableStringId(out, reExp.exportedName, state)
            writeNullableStringId(out, reExp.localName, state)
            out.writeU8(if (reExp.isWildcard) 1 else 0)
        }
        writeNullableStringId(out, ns.docComment, state)
    }

    private fun writeFieldDecl(out: ByteBufferWriter, field: DynamoFieldDecl, state: EncoderState) {
        out.writeVarUInt(state.stringId(field.name))
        out.writeVarUInt(state.typeId(field.type))
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(field.visibility))
        out.writeVarUInt(DynamoBytecodeFormat.modifierMaskToWire(field.modifiers))
        writeAnyValue(out, field.initialValue, state)
        out.writeU8(if (field.hasExplicitInitializer) 1 else 0)
        writeNullableStringId(out, field.getterFunctionId, state)
        writeNullableStringId(out, field.setterFunctionId, state)
        writeAnnotations(out, field.annotations, state)
        out.writeU8(if (field.isOptional) 1 else 0)
        writeNullableReflection(out, field.reflection, state)
        writeNullableStringId(out, field.docComment, state)
    }

    private fun writeConstructorDecl(
        out: ByteBufferWriter,
        ctor: DynamoConstructorDecl,
        state: EncoderState,
        fnCursor: IntArray
    ) {
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(ctor.visibility))
        out.writeVarUInt(fnCursor[0]++)
        out.writeVarUInt(ctor.superArgCount)
        writeAnnotations(out, ctor.annotations, state)
    }

    private fun writeMethodDecl(
        out: ByteBufferWriter,
        method: DynamoMethodDecl,
        state: EncoderState,
        fnCursor: IntArray
    ) {
        out.writeVarUInt(state.stringId(method.name))
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(method.visibility))
        out.writeVarUInt(DynamoBytecodeFormat.modifierMaskToWire(method.modifiers))
        out.writeVarUInt(fnCursor[0]++)
        writeAnnotations(out, method.annotations, state)
    }

    private fun buildFunctionsSection(
        topLevelInitIdx: Int,
        moduleFnIndices: IntArray,
        fnTable: List<DynamoFunctionDecl>,
        state: EncoderState
    ): ByteArray {
        val out = ByteBufferWriter(256 + fnTable.size * 64)
        out.writeVarSInt(topLevelInitIdx)
        writeIntArrayAsVarUInts(out, moduleFnIndices)
        out.writeVarUInt(fnTable.size)
        for (fn in fnTable) {
            writeFunctionDecl(out, fn, state)
        }
        return out.toByteArray()
    }

    private fun writeFunctionDecl(out: ByteBufferWriter, fn: DynamoFunctionDecl, state: EncoderState) {
        out.writeVarUInt(state.stringId(fn.id))
        out.writeVarUInt(state.stringId(fn.name))
        out.writeVarUInt(fn.params.size)
        for (p in fn.params) {
            writeParamDecl(out, p, state)
        }
        out.writeVarUInt(state.typeId(fn.returnType))
        var fnFlags = 0
        if (fn.isAsync) fnFlags = fnFlags or 1
        if (fn.isGenerator) fnFlags = fnFlags or 2
        if (fn.isExported) fnFlags = fnFlags or 4
        out.writeU8(fnFlags)
        out.writeU8(DynamoBytecodeFormat.visibilityToWire(fn.visibility))

        writeStringIdList(out, fn.captureNames, state)
        out.writeVarUInt(fn.captureIsByRef.size)
        for (byRef in fn.captureIsByRef) {
            out.writeU8(if (byRef) 1 else 0)
        }

        out.writeVarUInt(fn.registerCount)
        out.writeVarUInt(fn.registerTypes.size)
        for (rt in fn.registerTypes) {
            out.writeVarUInt(state.typeId(rt))
        }

        writeConstantPool(out, fn.constantPool, state)
        writeStringIdList(out, fn.icSlotNames, state)
        writeStringIdList(out, fn.typeParameters, state)
        out.writeVarUInt(DynamoBytecodeFormat.effectsToWire(fn.effects))
        writeNullableReflection(out, fn.reflection, state)
        writeAnnotations(out, fn.annotations, state)
        writeNullableStringId(out, fn.docComment, state)

        out.writeVarUInt(fn.tryRegions.size)
        for (tr in fn.tryRegions) {
            out.writeVarSInt(tr.tryStartBlock)
            out.writeVarSInt(tr.tryEndBlock)
            out.writeVarSInt(tr.catchBlock)
            out.writeVarSInt(tr.finallyBlock)
            out.writeVarSInt(tr.catchReg)
            writeNullableStringId(out, tr.catchTypeFqn, state)
        }

        out.writeVarUInt(fn.blocks.size)
        for (block in fn.blocks) {
            out.writeVarUInt(block.id)
            out.writeVarUInt(state.stringId(block.label))
            out.writeVarUInt(block.instructions.size)
            for (instr in block.instructions) {
                writeInstruction(out, instr, state)
            }
        }

        out.writeVarUInt(fn.nestedFunctions.size)
        for (nested in fn.nestedFunctions) {
            writeFunctionDecl(out, nested, state)
        }
    }

    private fun writeParamDecl(out: ByteBufferWriter, param: DynamoParamDecl, state: EncoderState) {
        out.writeVarUInt(state.stringId(param.name))
        out.writeVarUInt(state.typeId(param.type))
        writeNullableStringId(out, param.defaultValueFunctionId, state)
        var flags = 0
        if (param.isVariadic) flags = flags or 1
        if (param.isByRef) flags = flags or 2
        if (param.hasDefaultValue) flags = flags or 4
        out.writeU8(flags)
        writeAnyValue(out, param.defaultValue, state)
        writeAnnotations(out, param.annotations, state)
    }

    private fun writeConstantPool(out: ByteBufferWriter, pool: DynamoConstantPool, state: EncoderState) {
        out.writeVarUInt(pool.ints.size)
        for (v in pool.ints) out.writeVarSLong(v)

        out.writeVarUInt(pool.doubles.size)
        for (d in pool.doubles) out.writeU64LE(d.toRawBits())

        out.writeVarUInt(pool.strings.size)
        for (s in pool.strings) out.writeVarUInt(state.stringId(s))

        out.writeVarUInt(pool.symbols.size)
        for (sym in pool.symbols) out.writeVarUInt(state.symbolId(sym))

        out.writeVarUInt(pool.byteBlobs.size)
        for (blob in pool.byteBlobs) out.writeVarUInt(state.blobId(blob))

        out.writeVarUInt(pool.regexDescriptors.size)
        for (rx in pool.regexDescriptors) out.writeVarUInt(state.regexId(rx))

        out.writeVarUInt(pool.formatTemplates.size)
        for (ft in pool.formatTemplates) out.writeVarUInt(state.formatTemplateId(ft))

        out.writeVarUInt(pool.precompiledArtifacts.size)
        for (art in pool.precompiledArtifacts) out.writeVarUInt(state.artifactId(art))
    }

    private fun writeInstruction(out: ByteBufferWriter, instr: DynamoInstruction, state: EncoderState) {
        val entry = DynamoOpcodeWireTable.entryFor(instr.opcode)
        out.writeU16LE(entry.wireCode)
        val mask = entry.operandMask
        if ((mask and DynamoOpcodeWireTable.OP_DST) != 0) out.writeVarSInt(instr.dst)
        if ((mask and DynamoOpcodeWireTable.OP_SRC_A) != 0) out.writeVarSInt(instr.srcA)
        if ((mask and DynamoOpcodeWireTable.OP_SRC_B) != 0) out.writeVarSInt(instr.srcB)
        if ((mask and DynamoOpcodeWireTable.OP_SRC_C) != 0) out.writeVarSInt(instr.srcC)
        if ((mask and DynamoOpcodeWireTable.OP_CONST_INDEX) != 0) out.writeVarSInt(instr.constIndex)
        if ((mask and DynamoOpcodeWireTable.OP_SYMBOL_INDEX) != 0) out.writeVarSInt(instr.symbolIndex)
        if ((mask and DynamoOpcodeWireTable.OP_IMM_LONG) != 0) out.writeVarSLong(instr.immLong)
        if ((mask and DynamoOpcodeWireTable.OP_IMM_DOUBLE) != 0) out.writeU64LE(instr.immDouble.toRawBits())
        if ((mask and DynamoOpcodeWireTable.OP_IMM_BOOL) != 0) out.writeU8(if (instr.immBool) 1 else 0)
        if ((mask and DynamoOpcodeWireTable.OP_IC_SLOT) != 0) out.writeVarSInt(instr.icSlot)
        if ((mask and DynamoOpcodeWireTable.OP_TARGET_BLOCK) != 0) out.writeVarSInt(instr.targetBlock)
        if ((mask and DynamoOpcodeWireTable.OP_FALSE_BLOCK) != 0) out.writeVarSInt(instr.falseBlock)
        if ((mask and DynamoOpcodeWireTable.OP_PREDICATE) != 0) {
            out.writeU8(DynamoBytecodeFormat.predicateToWire(instr.predicate))
        }
        if ((mask and DynamoOpcodeWireTable.OP_SWITCH) != 0) {
            if (instr.switchKeys.size != instr.switchTargets.size) {
                throw DynamoBytecodeException(
                    "SWITCH_TABLE switchKeys.size (${instr.switchKeys.size}) != switchTargets.size (${instr.switchTargets.size})"
                )
            }
            out.writeVarUInt(instr.switchKeys.size)
            for (k in instr.switchKeys) out.writeVarSLong(k)
            for (t in instr.switchTargets) out.writeVarSInt(t)
        }
        if ((mask and DynamoOpcodeWireTable.OP_ARG_REGS) != 0) {
            out.writeVarUInt(instr.argRegs.size)
            for (r in instr.argRegs) out.writeVarSInt(r)
        }
        if ((mask and DynamoOpcodeWireTable.OP_TYPE_ARG) != 0) {
            val typeArg = instr.typeArg
            if (typeArg == null) {
                out.writeVarUInt(0)
            } else {
                out.writeVarUInt(state.typeId(typeArg) + 1)
            }
        }
    }

    private fun buildModuleDebugInfoSection(module: DynamoModule, fnTable: List<DynamoFunctionDecl>): ByteArray {
        val dbgStrings = DebugStringTable()
        val payload = ByteBufferWriter(128)
        payload.writeVarUInt(dbgStrings.intern(module.sourceFile))

        payload.writeVarUInt(module.interfaces.size)
        for (iface in module.interfaces) {
            writeDebugSpan(payload, iface.sourceSpan, dbgStrings)
        }
        payload.writeVarUInt(module.classes.size)
        for (cls in module.classes) {
            writeClassDebug(payload, cls, dbgStrings)
        }
        payload.writeVarUInt(module.enums.size)
        for (en in module.enums) {
            writeDebugSpan(payload, en.sourceSpan, dbgStrings)
        }
        payload.writeVarUInt(module.namespaces.size)
        for (ns in module.namespaces) {
            writeNamespaceDebug(payload, ns, dbgStrings)
        }
        payload.writeVarUInt(fnTable.size)
        for (fn in fnTable) {
            writeFunctionDebug(payload, fn, dbgStrings)
        }
        return finishDebugSection(dbgStrings, payload)
    }

    private fun buildFunctionDebugInfoSection(fnTable: List<DynamoFunctionDecl>): ByteArray {
        val dbgStrings = DebugStringTable()
        val payload = ByteBufferWriter(64)
        payload.writeVarUInt(fnTable.size)
        for (fn in fnTable) {
            writeFunctionDebug(payload, fn, dbgStrings)
        }
        return finishDebugSection(dbgStrings, payload)
    }

    private fun finishDebugSection(dbgStrings: DebugStringTable, payload: ByteBufferWriter): ByteArray {
        val strSection = buildStringsSection(dbgStrings.strings)
        val combined = ByteBufferWriter(strSection.size + payload.size)
        combined.writeRawBytes(strSection)
        combined.writeRawBytes(payload.toByteArray())
        return combined.toByteArray()
    }

    private fun writeClassDebug(out: ByteBufferWriter, cls: DynamoClassDecl, dbgStrings: DebugStringTable) {
        writeDebugSpan(out, cls.sourceSpan, dbgStrings)
        out.writeVarUInt(cls.nestedClasses.size)
        for (nested in cls.nestedClasses) {
            writeClassDebug(out, nested, dbgStrings)
        }
    }

    private fun writeNamespaceDebug(out: ByteBufferWriter, ns: DynamoNamespaceDecl, dbgStrings: DebugStringTable) {
        writeDebugSpan(out, ns.sourceSpan, dbgStrings)
        out.writeVarUInt(ns.interfaces.size)
        for (iface in ns.interfaces) writeDebugSpan(out, iface.sourceSpan, dbgStrings)
        out.writeVarUInt(ns.classes.size)
        for (cls in ns.classes) writeClassDebug(out, cls, dbgStrings)
        out.writeVarUInt(ns.enums.size)
        for (en in ns.enums) writeDebugSpan(out, en.sourceSpan, dbgStrings)
        out.writeVarUInt(ns.namespaces.size)
        for (sub in ns.namespaces) writeNamespaceDebug(out, sub, dbgStrings)
    }

    private fun writeFunctionDebug(out: ByteBufferWriter, fn: DynamoFunctionDecl, dbgStrings: DebugStringTable) {
        writeDebugSpan(out, fn.sourceSpan, dbgStrings)
        val fd = fn.frameDescriptor
        if (fd == null) {
            out.writeU8(0)
        } else {
            out.writeU8(1)
            out.writeVarUInt(dbgStrings.intern(fd.canonicalId))
            writeNullableDebugString(out, fd.originalClassName, dbgStrings)
            out.writeVarUInt(dbgStrings.intern(fd.originalFunctionName))
            out.writeVarUInt(dbgStrings.intern(fd.originalNamespace))
            out.writeVarUInt(dbgStrings.intern(fd.sourceFile))
            out.writeU8(if (fd.isStatic) 1 else 0)
            out.writeVarUInt(dbgStrings.intern(fd.callKind))
        }
        out.writeVarUInt(fn.blocks.size)
        for (block in fn.blocks) {
            var count = 0
            for (instr in block.instructions) {
                if (instr.line != -1) count++
            }
            out.writeVarUInt(count)
            for (idx in block.instructions.indices) {
                val line = block.instructions[idx].line
                if (line != -1) {
                    out.writeVarUInt(idx)
                    out.writeVarSInt(line)
                }
            }
        }
        out.writeVarUInt(fn.nestedFunctions.size)
        for (nested in fn.nestedFunctions) {
            writeFunctionDebug(out, nested, dbgStrings)
        }
    }

    private fun writeDebugSpan(out: ByteBufferWriter, span: DynamoSourceSpan?, dbgStrings: DebugStringTable) {
        if (span == null) {
            out.writeU8(0)
        } else {
            out.writeU8(1)
            out.writeVarUInt(dbgStrings.intern(span.file))
            out.writeVarSInt(span.startLine)
            out.writeVarSInt(span.startColumn)
            out.writeVarSInt(span.endLine)
            out.writeVarSInt(span.endColumn)
        }
    }

    private fun writeNullableDebugString(out: ByteBufferWriter, value: String?, dbgStrings: DebugStringTable) {
        if (value == null) {
            out.writeVarUInt(0)
        } else {
            out.writeVarUInt(dbgStrings.intern(value) + 1)
        }
    }

    private fun writeNullableStringId(out: ByteBufferWriter, value: String?, state: EncoderState) {
        if (value == null) {
            out.writeVarUInt(0)
        } else {
            out.writeVarUInt(state.stringId(value) + 1)
        }
    }

    private fun writeStringIdList(out: ByteBufferWriter, list: List<String>, state: EncoderState) {
        out.writeVarUInt(list.size)
        for (s in list) out.writeVarUInt(state.stringId(s))
    }

    private fun writeIntArrayAsVarUInts(out: ByteBufferWriter, arr: IntArray) {
        out.writeVarUInt(arr.size)
        for (v in arr) out.writeVarUInt(v)
    }

    private fun writeNullableReflection(out: ByteBufferWriter, refl: DynamoReflectionMetadata?, state: EncoderState) {
        if (refl == null) {
            out.writeU8(0)
        } else {
            out.writeU8(1)
            out.writeVarUInt(state.stringId(refl.originalName))
            out.writeVarUInt(state.stringId(refl.canonicalName))
            out.writeVarUInt(state.stringId(refl.originalNamespace))
            out.writeVarUInt(state.stringId(refl.originalQualifiedName))
            writeNullableStringId(out, refl.docComment, state)
            writeNullableStringId(out, refl.sourceLanguage, state)
            writeSortedStringMap(out, refl.attributes, state)
        }
    }

    private fun writeAnnotations(out: ByteBufferWriter, annotations: List<DynamoAnnotation>, state: EncoderState) {
        out.writeVarUInt(annotations.size)
        for (ann in annotations) {
            out.writeVarUInt(state.stringId(ann.fqn))
            writeSortedAnyMap(out, ann.arguments, state)
        }
    }

    private fun writeSortedStringMap(out: ByteBufferWriter, map: Map<String, String>, state: EncoderState) {
        out.writeVarUInt(map.size)
        for (k in map.keys.sorted()) {
            out.writeVarUInt(state.stringId(k))
            out.writeVarUInt(state.stringId(map.getValue(k)))
        }
    }

    private fun writeSortedAnyMap(out: ByteBufferWriter, map: Map<String, Any?>, state: EncoderState) {
        out.writeVarUInt(map.size)
        for (k in map.keys.sorted()) {
            out.writeVarUInt(state.stringId(k))
            writeAnyValue(out, map[k], state)
        }
    }

    private fun writeAnyValue(out: ByteBufferWriter, value: Any?, state: EncoderState) {
        when (value) {
            null -> out.writeU8(DynamoBytecodeFormat.ANY_NULL)
            is Boolean -> {
                out.writeU8(DynamoBytecodeFormat.ANY_BOOLEAN)
                out.writeU8(if (value) 1 else 0)
            }
            is Byte -> {
                out.writeU8(DynamoBytecodeFormat.ANY_BYTE)
                out.writeU8(value.toInt() and 0xFF)
            }
            is Short -> {
                out.writeU8(DynamoBytecodeFormat.ANY_SHORT)
                out.writeVarSInt(value.toInt())
            }
            is Int -> {
                out.writeU8(DynamoBytecodeFormat.ANY_INT)
                out.writeVarSInt(value)
            }
            is Long -> {
                out.writeU8(DynamoBytecodeFormat.ANY_LONG)
                out.writeVarSLong(value)
            }
            is Float -> {
                out.writeU8(DynamoBytecodeFormat.ANY_FLOAT)
                out.writeU32LE(value.toRawBits())
            }
            is Double -> {
                out.writeU8(DynamoBytecodeFormat.ANY_DOUBLE)
                out.writeU64LE(value.toRawBits())
            }
            is String -> {
                out.writeU8(DynamoBytecodeFormat.ANY_STRING)
                out.writeVarUInt(state.stringId(value))
            }
            is ByteArray -> {
                out.writeU8(DynamoBytecodeFormat.ANY_BYTES)
                out.writeVarUInt(state.blobId(value))
            }
            is DynamoAnnotation -> {
                out.writeU8(DynamoBytecodeFormat.ANY_ANNOTATION)
                out.writeVarUInt(state.stringId(value.fqn))
                writeSortedAnyMap(out, value.arguments, state)
            }
            is List<*> -> {
                out.writeU8(DynamoBytecodeFormat.ANY_LIST)
                out.writeVarUInt(value.size)
                for (item in value) writeAnyValue(out, item, state)
            }
            is Map<*, *> -> {
                out.writeU8(DynamoBytecodeFormat.ANY_MAP)
                val entries = value.entries.sortedBy { it.key?.toString() ?: "" }
                out.writeVarUInt(entries.size)
                for (entry in entries) {
                    writeAnyValue(out, entry.key, state)
                    writeAnyValue(out, entry.value, state)
                }
            }
            is Char -> {
                out.writeU8(DynamoBytecodeFormat.ANY_CHAR)
                out.writeVarUInt(value.code)
            }
            Unit -> out.writeU8(DynamoBytecodeFormat.ANY_UNIT)
            else -> {
                out.writeU8(DynamoBytecodeFormat.ANY_FALLBACK_STRING)
                out.writeVarUInt(state.stringId(value.toString()))
            }
        }
    }

    private class DebugStringTable {
        val strings = ArrayList<String>()
        private val map = HashMap<String, Int>()

        fun intern(value: String): Int = map.getOrPut(value) {
            val id = strings.size
            strings.add(value)
            id
        }
    }

    private class TypeRecord(
        val tag: Int,
        val strId: Int = -1,
        val typeIds: IntArray = IntArray(0),
        val flag: Boolean = false
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TypeRecord) return false
            return tag == other.tag &&
                strId == other.strId &&
                flag == other.flag &&
                typeIds.contentEquals(other.typeIds)
        }

        override fun hashCode(): Int {
            var res = tag
            res = 31 * res + strId
            res = 31 * res + flag.hashCode()
            res = 31 * res + typeIds.contentHashCode()
            return res
        }
    }

    private class EncoderState {
        val strings = ArrayList<String>()
        private val stringMap = HashMap<String, Int>()

        val symbolStringIds = ArrayList<Int>()
        private val symbolMap = HashMap<String, Int>()

        val typeRecords = ArrayList<TypeRecord>()
        private val typeMap = HashMap<TypeRecord, Int>()
        private val typeObjectCache = HashMap<DynamoType, Int>()

        val blobs = ArrayList<ByteArray>()
        private val blobHashBuckets = HashMap<Int, ArrayList<Int>>()

        val regexes = ArrayList<DynamoRegexDescriptor>()
        private val regexMap = HashMap<DynamoRegexDescriptor, Int>()

        val formatTemplates = ArrayList<DynamoFormatTemplateDescriptor>()
        private val formatMap = HashMap<DynamoFormatTemplateDescriptor, Int>()

        val artifacts = ArrayList<DynamoPrecompiledArtifactDescriptor>()
        private val artifactMap = HashMap<DynamoPrecompiledArtifactDescriptor, Int>()

        fun internString(s: String): Int = stringMap.getOrPut(s) {
            val id = strings.size
            strings.add(s)
            id
        }

        fun stringId(s: String): Int =
            stringMap[s] ?: throw DynamoBytecodeException("Uninterned string '$s'")

        fun internSymbol(sym: String): Int = symbolMap.getOrPut(sym) {
            val strId = internString(sym)
            val id = symbolStringIds.size
            symbolStringIds.add(strId)
            id
        }

        fun symbolId(sym: String): Int =
            symbolMap[sym] ?: throw DynamoBytecodeException("Uninterned symbol '$sym'")

        fun internType(type: DynamoType): Int {
            typeObjectCache[type]?.let { return it }
            val record = when (type) {
                DynamoType.Void -> TypeRecord(DynamoBytecodeFormat.TYPE_VOID)
                DynamoType.Bool -> TypeRecord(DynamoBytecodeFormat.TYPE_BOOL)
                DynamoType.I8 -> TypeRecord(DynamoBytecodeFormat.TYPE_I8)
                DynamoType.U8 -> TypeRecord(DynamoBytecodeFormat.TYPE_U8)
                DynamoType.I16 -> TypeRecord(DynamoBytecodeFormat.TYPE_I16)
                DynamoType.I32 -> TypeRecord(DynamoBytecodeFormat.TYPE_I32)
                DynamoType.I64 -> TypeRecord(DynamoBytecodeFormat.TYPE_I64)
                DynamoType.F32 -> TypeRecord(DynamoBytecodeFormat.TYPE_F32)
                DynamoType.F64 -> TypeRecord(DynamoBytecodeFormat.TYPE_F64)
                DynamoType.Str -> TypeRecord(DynamoBytecodeFormat.TYPE_STR)
                DynamoType.Dynamic -> TypeRecord(DynamoBytecodeFormat.TYPE_DYNAMIC)
                is DynamoType.Ref -> TypeRecord(DynamoBytecodeFormat.TYPE_REF, strId = internString(type.fqn))
                is DynamoType.GenericRef -> {
                    val strId = internString(type.fqn)
                    val args = IntArray(type.typeArguments.size) { internType(type.typeArguments[it]) }
                    TypeRecord(DynamoBytecodeFormat.TYPE_GENERIC_REF, strId = strId, typeIds = args)
                }
                is DynamoType.Union -> {
                    val ids = IntArray(type.types.size) { internType(type.types[it]) }
                    TypeRecord(DynamoBytecodeFormat.TYPE_UNION, typeIds = ids)
                }
                is DynamoType.ArrayOf -> {
                    TypeRecord(DynamoBytecodeFormat.TYPE_ARRAY_OF, typeIds = intArrayOf(internType(type.elementType)))
                }
                is DynamoType.MapOf -> {
                    val kId = internType(type.keyType)
                    val vId = internType(type.valueType)
                    TypeRecord(DynamoBytecodeFormat.TYPE_MAP_OF, typeIds = intArrayOf(kId, vId))
                }
                is DynamoType.Tuple -> {
                    val ids = IntArray(type.elements.size) { internType(type.elements[it]) }
                    TypeRecord(DynamoBytecodeFormat.TYPE_TUPLE, typeIds = ids)
                }
                is DynamoType.Nullable -> {
                    TypeRecord(DynamoBytecodeFormat.TYPE_NULLABLE, typeIds = intArrayOf(internType(type.inner)))
                }
                is DynamoType.ByRef -> {
                    TypeRecord(DynamoBytecodeFormat.TYPE_BY_REF, typeIds = intArrayOf(internType(type.inner)))
                }
                is DynamoType.TypeVar -> {
                    val strId = internString(type.name)
                    val bounds = IntArray(type.upperBounds.size) { internType(type.upperBounds[it]) }
                    TypeRecord(DynamoBytecodeFormat.TYPE_TYPE_VAR, strId = strId, typeIds = bounds)
                }
                is DynamoType.FunctionType -> {
                    val ids = IntArray(type.paramTypes.size + 1)
                    for (i in type.paramTypes.indices) {
                        ids[i] = internType(type.paramTypes[i])
                    }
                    ids[type.paramTypes.size] = internType(type.returnType)
                    TypeRecord(DynamoBytecodeFormat.TYPE_FUNCTION_TYPE, typeIds = ids, flag = type.isAsync)
                }
            }
            val id = typeMap.getOrPut(record) {
                val idx = typeRecords.size
                typeRecords.add(record)
                idx
            }
            typeObjectCache[type] = id
            return id
        }

        fun typeId(type: DynamoType): Int =
            typeObjectCache[type] ?: internType(type)

        fun internBlob(bytes: ByteArray): Int {
            val h = bytes.contentHashCode()
            val bucket = blobHashBuckets.getOrPut(h) { ArrayList(1) }
            for (idx in bucket) {
                if (blobs[idx].contentEquals(bytes)) return idx
            }
            val idx = blobs.size
            blobs.add(bytes.copyOf())
            bucket.add(idx)
            return idx
        }

        fun blobId(bytes: ByteArray): Int = internBlob(bytes)

        fun internRegex(r: DynamoRegexDescriptor): Int = regexMap.getOrPut(r) {
            internString(r.pattern)
            internString(r.flags)
            for (k in r.namedGroups.keys.sorted()) internString(k)
            val idx = regexes.size
            regexes.add(r)
            idx
        }

        fun regexId(r: DynamoRegexDescriptor): Int =
            regexMap[r] ?: throw DynamoBytecodeException("Uninterned regex")

        fun internFormatTemplate(ft: DynamoFormatTemplateDescriptor): Int = formatMap.getOrPut(ft) {
            internString(ft.rawPattern)
            for (seg in ft.segments) internString(seg)
            val idx = formatTemplates.size
            formatTemplates.add(ft)
            idx
        }

        fun formatTemplateId(ft: DynamoFormatTemplateDescriptor): Int =
            formatMap[ft] ?: throw DynamoBytecodeException("Uninterned format template")

        fun internArtifact(art: DynamoPrecompiledArtifactDescriptor): Int {
            val copy = art.copy(binaryPayload = art.binaryPayload.copyOf())
            return artifactMap.getOrPut(copy) {
                internString(copy.kindTag)
                internString(copy.key)
                internSortedAnyMap(copy.payload)
                internBlob(copy.binaryPayload)
                val idx = artifacts.size
                artifacts.add(copy)
                idx
            }
        }

        fun artifactId(art: DynamoPrecompiledArtifactDescriptor): Int =
            artifactMap[art] ?: internArtifact(art)

        fun internReflection(refl: DynamoReflectionMetadata) {
            internString(refl.originalName)
            internString(refl.canonicalName)
            internString(refl.originalNamespace)
            internString(refl.originalQualifiedName)
            refl.docComment?.let(::internString)
            refl.sourceLanguage?.let(::internString)
            internSortedStringMap(refl.attributes)
        }

        fun internAnnotations(annotations: List<DynamoAnnotation>) {
            for (ann in annotations) {
                internString(ann.fqn)
                internSortedAnyMap(ann.arguments)
            }
        }

        fun internSortedStringMap(map: Map<String, String>) {
            for (k in map.keys.sorted()) {
                internString(k)
                internString(map.getValue(k))
            }
        }

        fun internSortedAnyMap(map: Map<String, Any?>) {
            for (k in map.keys.sorted()) {
                internString(k)
                internAny(map[k])
            }
        }

        fun internAny(value: Any?) {
            when (value) {
                null, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double, is Char, Unit -> Unit
                is String -> internString(value)
                is ByteArray -> internBlob(value)
                is DynamoAnnotation -> {
                    internString(value.fqn)
                    internSortedAnyMap(value.arguments)
                }
                is List<*> -> {
                    for (item in value) internAny(item)
                }
                is Map<*, *> -> {
                    val entries = value.entries.sortedBy { it.key?.toString() ?: "" }
                    for (entry in entries) {
                        internAny(entry.key)
                        internAny(entry.value)
                    }
                }
                else -> internString(value.toString())
            }
        }

        fun internField(field: DynamoFieldDecl) {
            internString(field.name)
            internType(field.type)
            internAny(field.initialValue)
            field.getterFunctionId?.let(::internString)
            field.setterFunctionId?.let(::internString)
            internAnnotations(field.annotations)
            field.reflection?.let(::internReflection)
            field.docComment?.let(::internString)
        }

        fun internInterface(iface: DynamoInterfaceDecl, registerFn: (DynamoFunctionDecl) -> Int) {
            internString(iface.name)
            internString(iface.packageName)
            for (s in iface.superInterfaces) internString(s)
            for (m in iface.methods) {
                internString(m.name)
                internAnnotations(m.annotations)
                registerFn(m.function)
            }
            internSortedAnyMap(iface.constants)
            internAnnotations(iface.annotations)
            for (tp in iface.typeParameters) internString(tp)
            for (p in iface.properties) internField(p)
            iface.reflection?.let(::internReflection)
            iface.docComment?.let(::internString)
        }

        fun internClass(cls: DynamoClassDecl, registerFn: (DynamoFunctionDecl) -> Int) {
            internString(cls.name)
            internString(cls.packageName)
            cls.superClass?.let(::internString)
            for (i in cls.interfaces) internString(i)
            for (tp in cls.typeParameters) internString(tp)
            for (f in cls.fields) internField(f)
            for (sf in cls.staticFields) internField(sf)
            for (c in cls.constructors) {
                internAnnotations(c.annotations)
                registerFn(c.function)
            }
            for (m in cls.methods) {
                internString(m.name)
                internAnnotations(m.annotations)
                registerFn(m.function)
            }
            for (sm in cls.staticMethods) {
                internString(sm.name)
                internAnnotations(sm.annotations)
                registerFn(sm.function)
            }
            internSortedAnyMap(cls.constants)
            internAnnotations(cls.annotations)
            for (tr in cls.traits) internString(tr)
            for (nested in cls.nestedClasses) internClass(nested, registerFn)
            cls.reflection?.let(::internReflection)
            cls.docComment?.let(::internString)
        }

        fun internEnum(en: DynamoEnumDecl, registerFn: (DynamoFunctionDecl) -> Int) {
            internString(en.name)
            internString(en.packageName)
            en.backingType?.let(::internType)
            for (i in en.interfaces) internString(i)
            for (entry in en.entries) {
                internString(entry.name)
                internAny(entry.backingValue)
            }
            for (m in en.methods) {
                internString(m.name)
                internAnnotations(m.annotations)
                registerFn(m.function)
            }
            for (sm in en.staticMethods) {
                internString(sm.name)
                internAnnotations(sm.annotations)
                registerFn(sm.function)
            }
            internSortedAnyMap(en.constants)
            internAnnotations(en.annotations)
            en.reflection?.let(::internReflection)
            en.docComment?.let(::internString)
        }

        fun internNamespace(ns: DynamoNamespaceDecl, registerFn: (DynamoFunctionDecl) -> Int) {
            internString(ns.name)
            internString(ns.canonicalName)
            internString(ns.originalName)
            for (fn in ns.functions) registerFn(fn)
            for (iface in ns.interfaces) internInterface(iface, registerFn)
            for (cls in ns.classes) internClass(cls, registerFn)
            for (en in ns.enums) internEnum(en, registerFn)
            for (sub in ns.namespaces) internNamespace(sub, registerFn)
            internSortedAnyMap(ns.constants)
            for (p in ns.properties) internField(p)
            for (exp in ns.exports) {
                internString(exp.exportedName)
                internString(exp.localSymbolName)
            }
            for (reExp in ns.reExports) {
                internString(reExp.fromModule)
                reExp.exportedName?.let(::internString)
                reExp.localName?.let(::internString)
            }
            ns.docComment?.let(::internString)
        }

        fun internFunction(fn: DynamoFunctionDecl) {
            internString(fn.id)
            internString(fn.name)
            for (p in fn.params) {
                internString(p.name)
                internType(p.type)
                p.defaultValueFunctionId?.let(::internString)
                internAny(p.defaultValue)
                internAnnotations(p.annotations)
            }
            internType(fn.returnType)
            for (cap in fn.captureNames) internString(cap)
            for (rt in fn.registerTypes) internType(rt)
            for (s in fn.constantPool.strings) internString(s)
            for (sym in fn.constantPool.symbols) internSymbol(sym)
            for (blob in fn.constantPool.byteBlobs) internBlob(blob)
            for (rx in fn.constantPool.regexDescriptors) internRegex(rx)
            for (ft in fn.constantPool.formatTemplates) internFormatTemplate(ft)
            for (art in fn.constantPool.precompiledArtifacts) internArtifact(art)
            for (ic in fn.icSlotNames) internString(ic)
            for (tp in fn.typeParameters) internString(tp)
            fn.reflection?.let(::internReflection)
            internAnnotations(fn.annotations)
            fn.docComment?.let(::internString)
            for (tr in fn.tryRegions) {
                tr.catchTypeFqn?.let(::internString)
            }
            for (block in fn.blocks) {
                internString(block.label)
                for (instr in block.instructions) {
                    instr.typeArg?.let(::internType)
                }
            }
            for (nested in fn.nestedFunctions) {
                internFunction(nested)
            }
        }
    }

    private class ByteBufferWriter(initialCapacity: Int = 256) {
        private var buf: ByteArray = ByteArray(initialCapacity.coerceAtLeast(16))
        var size: Int = 0
            private set

        private fun ensureCapacity(extra: Int) {
            val needed = size + extra
            if (needed <= buf.size) return
            var nextCap = buf.size
            while (nextCap < needed) {
                nextCap = nextCap shl 1
            }
            buf = buf.copyOf(nextCap)
        }

        fun writeU8(v: Int) {
            ensureCapacity(1)
            buf[size++] = (v and 0xFF).toByte()
        }

        fun writeU16LE(v: Int) {
            ensureCapacity(2)
            buf[size++] = (v and 0xFF).toByte()
            buf[size++] = ((v ushr 8) and 0xFF).toByte()
        }

        fun writeU32LE(v: Int) {
            ensureCapacity(4)
            buf[size++] = (v and 0xFF).toByte()
            buf[size++] = ((v ushr 8) and 0xFF).toByte()
            buf[size++] = ((v ushr 16) and 0xFF).toByte()
            buf[size++] = ((v ushr 24) and 0xFF).toByte()
        }

        fun writeU64LE(v: Long) {
            ensureCapacity(8)
            buf[size++] = (v and 0xFFL).toByte()
            buf[size++] = ((v ushr 8) and 0xFFL).toByte()
            buf[size++] = ((v ushr 16) and 0xFFL).toByte()
            buf[size++] = ((v ushr 24) and 0xFFL).toByte()
            buf[size++] = ((v ushr 32) and 0xFFL).toByte()
            buf[size++] = ((v ushr 40) and 0xFFL).toByte()
            buf[size++] = ((v ushr 48) and 0xFFL).toByte()
            buf[size++] = ((v ushr 56) and 0xFFL).toByte()
        }

        fun writeVarUInt(value: Int) {
            var v = value
            while (true) {
                if ((v and 0x7F.inv()) == 0) {
                    writeU8(v)
                    return
                }
                writeU8((v and 0x7F) or 0x80)
                v = v ushr 7
            }
        }

        fun writeVarSInt(value: Int) {
            writeVarUInt((value shl 1) xor (value shr 31))
        }

        fun writeVarULong(value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    writeU8(v.toInt())
                    return
                }
                writeU8(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
        }

        fun writeVarSLong(value: Long) {
            writeVarULong((value shl 1) xor (value shr 63))
        }

        fun writeRawBytes(src: ByteArray) {
            if (src.isEmpty()) return
            ensureCapacity(src.size)
            src.copyInto(buf, destinationOffset = size)
            size += src.size
        }

        fun toByteArray(): ByteArray = buf.copyOf(size)
    }
}
