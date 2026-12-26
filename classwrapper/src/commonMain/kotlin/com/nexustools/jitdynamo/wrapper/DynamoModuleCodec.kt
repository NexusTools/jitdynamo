package com.nexustools.jitdynamo.wrapper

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
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoNumericKind
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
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

/**
 * Pure Kotlin Multiplatform binary + Base64 codec for embedding and restoring full
 * [DynamoModule] graphs inside generated `<Lib>Runtime` wrapper facades.
 */
object DynamoModuleCodec {
    private const val MAGIC = 0x44594E43 // "DYNC"
    private const val MIN_SUPPORTED_VERSION = 2
    private const val FORMAT_VERSION = 3

    private val base64Alphabet =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val base64Lookup = IntArray(256) { -1 }.apply {
        for (i in base64Alphabet.indices) {
            this[base64Alphabet[i].code] = i
        }
    }

    @kotlin.jvm.JvmStatic
    fun encodeToBase64(module: DynamoModule): String = encodeBase64(encodeToBytes(module))

    @kotlin.jvm.JvmStatic
    fun encodeToBase64Chunks(module: DynamoModule, chunkSize: Int = 16384): List<String> {
        require(chunkSize > 0) { "chunkSize must be > 0, got $chunkSize" }
        val encoded = encodeToBase64(module)
        if (encoded.isEmpty()) return listOf("")
        val chunks = ArrayList<String>((encoded.length + chunkSize - 1) / chunkSize)
        var offset = 0
        while (offset < encoded.length) {
            val end = minOf(offset + chunkSize, encoded.length)
            chunks.add(encoded.substring(offset, end))
            offset = end
        }
        return chunks
    }

    @kotlin.jvm.JvmStatic
    fun decodeFromBase64(encoded: String): DynamoModule = decodeFromBytes(decodeBase64(encoded))

    @kotlin.jvm.JvmStatic
    fun decodeFromBase64Chunks(vararg chunks: String): DynamoModule =
        decodeFromBase64(chunks.joinToString(""))

    @kotlin.jvm.JvmStatic
    fun encodeToBytes(module: DynamoModule): ByteArray {
        val w = ByteWriter()
        w.writeInt(MAGIC)
        w.writeInt(FORMAT_VERSION)
        w.writeModule(module)
        return w.toByteArray()
    }

    @kotlin.jvm.JvmStatic
    fun decodeFromBytes(bytes: ByteArray): DynamoModule {
        val r = ByteReader(bytes)
        val magic = r.readInt()
        require(magic == MAGIC) { "Invalid DynamoModule binary magic: 0x${magic.toString(16)}" }
        val version = r.readInt()
        require(version == MIN_SUPPORTED_VERSION || version == FORMAT_VERSION) {
            "Unsupported DynamoModule codec version: $version"
        }
        return r.readModule()
    }

    private fun encodeBase64(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(base64Alphabet[(triple ushr 18) and 0x3F])
            out.append(base64Alphabet[(triple ushr 12) and 0x3F])
            out.append(if (hasB1) base64Alphabet[(triple ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) base64Alphabet[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    private fun decodeBase64(text: String): ByteArray {
        val cleaned = buildString(text.length) {
            for (ch in text) {
                if (!ch.isWhitespace()) append(ch)
            }
        }
        if (cleaned.isEmpty()) return ByteArray(0)
        require(cleaned.length % 4 == 0) { "Invalid Base64 length: ${cleaned.length}" }
        var padding = 0
        if (cleaned.endsWith("==")) padding = 2 else if (cleaned.endsWith("=")) padding = 1
        val out = ByteArray((cleaned.length / 4) * 3 - padding)
        var outPos = 0
        var i = 0
        while (i < cleaned.length) {
            val c0 = decodeBase64Char(cleaned[i])
            val c1 = decodeBase64Char(cleaned[i + 1])
            val ch2 = cleaned[i + 2]
            val ch3 = cleaned[i + 3]
            val c2 = if (ch2 == '=') 0 else decodeBase64Char(ch2)
            val c3 = if (ch3 == '=') 0 else decodeBase64Char(ch3)
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            out[outPos++] = ((triple ushr 16) and 0xFF).toByte()
            if (ch2 != '=' && outPos < out.size) {
                out[outPos++] = ((triple ushr 8) and 0xFF).toByte()
            }
            if (ch3 != '=' && outPos < out.size) {
                out[outPos++] = (triple and 0xFF).toByte()
            }
            i += 4
        }
        return out
    }

    private fun decodeBase64Char(ch: Char): Int {
        val code = ch.code
        val decoded = if (code < base64Lookup.size) base64Lookup[code] else -1
        require(decoded >= 0) { "Invalid Base64 character: '$ch'" }
        return decoded
    }

    private class ByteWriter {
        private var buf = ByteArray(1024)
        private var pos = 0

        private fun ensure(extra: Int) {
            val needed = pos + extra
            if (needed <= buf.size) return
            var nextCap = buf.size
            while (nextCap < needed) {
                nextCap *= 2
            }
            buf = buf.copyOf(nextCap)
        }

        fun toByteArray(): ByteArray = buf.copyOf(pos)

        fun writeByte(v: Int) {
            ensure(1)
            buf[pos++] = (v and 0xFF).toByte()
        }

        fun writeBoolean(v: Boolean) {
            writeByte(if (v) 1 else 0)
        }

        fun writeInt(v: Int) {
            ensure(4)
            buf[pos++] = ((v ushr 24) and 0xFF).toByte()
            buf[pos++] = ((v ushr 16) and 0xFF).toByte()
            buf[pos++] = ((v ushr 8) and 0xFF).toByte()
            buf[pos++] = (v and 0xFF).toByte()
        }

        fun writeLong(v: Long) {
            ensure(8)
            buf[pos++] = ((v ushr 56) and 0xFF).toByte()
            buf[pos++] = ((v ushr 48) and 0xFF).toByte()
            buf[pos++] = ((v ushr 40) and 0xFF).toByte()
            buf[pos++] = ((v ushr 32) and 0xFF).toByte()
            buf[pos++] = ((v ushr 24) and 0xFF).toByte()
            buf[pos++] = ((v ushr 16) and 0xFF).toByte()
            buf[pos++] = ((v ushr 8) and 0xFF).toByte()
            buf[pos++] = (v and 0xFF).toByte()
        }

        fun writeFloat(v: Float) = writeInt(v.toRawBits())

        fun writeDouble(v: Double) = writeLong(v.toRawBits())

        fun writeByteArray(bytes: ByteArray) {
            writeInt(bytes.size)
            ensure(bytes.size)
            bytes.copyInto(buf, destinationOffset = pos)
            pos += bytes.size
        }

        fun writeString(value: String) {
            writeByteArray(value.encodeToByteArray())
        }

        fun writeNullableString(value: String?) {
            if (value == null) {
                writeBoolean(false)
            } else {
                writeBoolean(true)
                writeString(value)
            }
        }

        inline fun <T> writeList(items: List<T>, writeItem: (T) -> Unit) {
            writeInt(items.size)
            for (item in items) {
                writeItem(item)
            }
        }

        inline fun <T> writeNullable(value: T?, writeItem: (T) -> Unit) {
            if (value == null) {
                writeBoolean(false)
            } else {
                writeBoolean(true)
                writeItem(value)
            }
        }

        fun writeStringMap(map: Map<String, String>) {
            writeInt(map.size)
            for ((k, v) in map) {
                writeString(k)
                writeString(v)
            }
        }

        fun writeStringIntMap(map: Map<String, Int>) {
            writeInt(map.size)
            for ((k, v) in map) {
                writeString(k)
                writeInt(v)
            }
        }

        fun writeAnyMap(map: Map<String, Any?>) {
            writeInt(map.size)
            for ((k, v) in map) {
                writeString(k)
                writeAny(v)
            }
        }

        fun writeAny(value: Any?) {
            when (DynamoPlatformNumbers.numericKindOrNull(value)) {
                DynamoNumericKind.BYTE -> {
                    writeByte(2)
                    writeByte((value as Number).toInt())
                }
                DynamoNumericKind.SHORT -> {
                    writeByte(3)
                    writeInt((value as Number).toInt())
                }
                DynamoNumericKind.INT -> {
                    writeByte(4)
                    writeInt((value as Number).toInt())
                }
                DynamoNumericKind.LONG -> {
                    writeByte(5)
                    writeLong(value as Long)
                }
                DynamoNumericKind.FLOAT -> {
                    writeByte(6)
                    writeFloat((value as Number).toFloat())
                }
                DynamoNumericKind.DOUBLE -> {
                    writeByte(7)
                    writeDouble((value as Number).toDouble())
                }
                null -> when (value) {
                    null -> writeByte(0)
                    is Boolean -> {
                        writeByte(1)
                        writeBoolean(value)
                    }
                    is Char -> {
                        writeByte(8)
                        writeInt(value.code)
                    }
                    is String -> {
                        writeByte(9)
                        writeString(value)
                    }
                    is ByteArray -> {
                        writeByte(10)
                        writeByteArray(value)
                    }
                    is List<*> -> {
                        writeByte(11)
                        writeInt(value.size)
                        for (item in value) {
                            writeAny(item)
                        }
                    }
                    is Map<*, *> -> {
                        writeByte(12)
                        writeInt(value.size)
                        for ((k, v) in value) {
                            writeAny(k)
                            writeAny(v)
                        }
                    }
                    else -> {
                        writeByte(9)
                        writeString(value.toString())
                    }
                }
            }
        }

        fun writeType(type: DynamoType) {
            when (type) {
                DynamoType.Void -> writeByte(0)
                DynamoType.Bool -> writeByte(1)
                DynamoType.I8 -> writeByte(2)
                DynamoType.U8 -> writeByte(3)
                DynamoType.I16 -> writeByte(4)
                DynamoType.I32 -> writeByte(5)
                DynamoType.I64 -> writeByte(6)
                DynamoType.F32 -> writeByte(7)
                DynamoType.F64 -> writeByte(8)
                DynamoType.Str -> writeByte(9)
                DynamoType.Dynamic -> writeByte(10)
                is DynamoType.Ref -> {
                    writeByte(11)
                    writeString(type.fqn)
                }
                is DynamoType.GenericRef -> {
                    writeByte(12)
                    writeString(type.fqn)
                    writeList(type.typeArguments) { writeType(it) }
                }
                is DynamoType.Union -> {
                    writeByte(13)
                    writeList(type.types) { writeType(it) }
                }
                is DynamoType.ArrayOf -> {
                    writeByte(14)
                    writeType(type.elementType)
                }
                is DynamoType.MapOf -> {
                    writeByte(15)
                    writeType(type.keyType)
                    writeType(type.valueType)
                }
                is DynamoType.Tuple -> {
                    writeByte(16)
                    writeList(type.elements) { writeType(it) }
                }
                is DynamoType.Nullable -> {
                    writeByte(17)
                    writeType(type.inner)
                }
                is DynamoType.ByRef -> {
                    writeByte(18)
                    writeType(type.inner)
                }
                is DynamoType.TypeVar -> {
                    writeByte(19)
                    writeString(type.name)
                    writeList(type.upperBounds) { writeType(it) }
                }
                is DynamoType.FunctionType -> {
                    writeByte(20)
                    writeList(type.paramTypes) { writeType(it) }
                    writeType(type.returnType)
                    writeBoolean(type.isAsync)
                }
            }
        }

        fun writeSourceSpan(span: DynamoSourceSpan) {
            writeString(span.file)
            writeInt(span.startLine)
            writeInt(span.startColumn)
            writeInt(span.endLine)
            writeInt(span.endColumn)
        }

        fun writeReflection(meta: DynamoReflectionMetadata) {
            writeString(meta.originalName)
            writeString(meta.canonicalName)
            writeString(meta.originalNamespace)
            writeString(meta.originalQualifiedName)
            writeNullableString(meta.docComment)
            writeNullableString(meta.sourceLanguage)
            writeStringMap(meta.attributes)
        }

        fun writeAnnotation(annotation: DynamoAnnotation) {
            writeString(annotation.fqn)
            writeAnyMap(annotation.arguments)
        }

        fun writeRegexDescriptor(desc: DynamoRegexDescriptor) {
            writeString(desc.pattern)
            writeString(desc.flags)
            writeInt(desc.dialect.ordinal)
            writeInt(desc.delimiter.code)
            writeStringIntMap(desc.namedGroups)
        }

        fun writeFormatTemplate(desc: DynamoFormatTemplateDescriptor) {
            writeInt(desc.kind.ordinal)
            writeString(desc.rawPattern)
            writeList(desc.segments) { writeString(it) }
        }

        fun writePrecompiledArtifact(desc: DynamoPrecompiledArtifactDescriptor) {
            writeString(desc.kindTag)
            writeString(desc.key)
            writeAnyMap(desc.payload)
            writeByteArray(desc.binaryPayload)
        }

        fun writeConstantPool(pool: DynamoConstantPool) {
            writeInt(pool.ints.size)
            for (v in pool.ints) writeLong(v)
            writeInt(pool.doubles.size)
            for (v in pool.doubles) writeDouble(v)
            writeInt(pool.strings.size)
            for (v in pool.strings) writeString(v)
            writeInt(pool.symbols.size)
            for (v in pool.symbols) writeString(v)
            writeInt(pool.byteBlobs.size)
            for (v in pool.byteBlobs) writeByteArray(v)
            writeInt(pool.regexDescriptors.size)
            for (v in pool.regexDescriptors) writeRegexDescriptor(v)
            writeInt(pool.formatTemplates.size)
            for (v in pool.formatTemplates) writeFormatTemplate(v)
            writeInt(pool.precompiledArtifacts.size)
            for (v in pool.precompiledArtifacts) writePrecompiledArtifact(v)
        }

        fun writeInstruction(insn: DynamoInstruction) {
            writeInt(insn.opcode.ordinal)
            writeInt(insn.dst)
            writeInt(insn.srcA)
            writeInt(insn.srcB)
            writeInt(insn.srcC)
            writeInt(insn.constIndex)
            writeInt(insn.symbolIndex)
            writeLong(insn.immLong)
            writeDouble(insn.immDouble)
            writeBoolean(insn.immBool)
            writeInt(insn.icSlot)
            writeInt(insn.targetBlock)
            writeInt(insn.falseBlock)
            writeInt(insn.predicate.ordinal)
            writeInt(insn.switchKeys.size)
            for (k in insn.switchKeys) writeLong(k)
            writeInt(insn.switchTargets.size)
            for (t in insn.switchTargets) writeInt(t)
            writeInt(insn.argRegs.size)
            for (r in insn.argRegs) writeInt(r)
            writeNullable(insn.typeArg) { writeType(it) }
            writeInt(insn.line)
        }

        fun writeBasicBlock(block: DynamoBasicBlock) {
            writeInt(block.id)
            writeString(block.label)
            writeList(block.instructions) { writeInstruction(it) }
        }

        fun writeTryRegion(region: DynamoTryRegion) {
            writeInt(region.tryStartBlock)
            writeInt(region.tryEndBlock)
            writeInt(region.catchBlock)
            writeInt(region.finallyBlock)
            writeInt(region.catchReg)
            writeNullableString(region.catchTypeFqn)
        }

        fun writeParam(param: DynamoParamDecl) {
            writeString(param.name)
            writeType(param.type)
            writeNullableString(param.defaultValueFunctionId)
            writeBoolean(param.isVariadic)
            writeBoolean(param.isByRef)
            writeList(param.annotations) { writeAnnotation(it) }
            writeAny(param.defaultValue)
            writeBoolean(param.hasDefaultValue)
        }

        fun writeEffects(effects: DynamoFunctionEffects) {
            writeBoolean(effects.isPure)
            writeBoolean(effects.isReadOnly)
            writeBoolean(effects.isNoThrow)
            writeBoolean(effects.isNoAlloc)
            writeBoolean(effects.isLeaf)
            writeBoolean(effects.isTailRecursive)
            writeBoolean(effects.isInlineCandidate)
            writeBoolean(effects.isNeverInline)
            writeBoolean(effects.mayMutateGlobals)
            writeBoolean(effects.mayEscapeArgs)
        }

        fun writeStackFrame(frame: DynamoStackFrameDescriptor) {
            writeString(frame.canonicalId)
            writeNullableString(frame.originalClassName)
            writeString(frame.originalFunctionName)
            writeString(frame.originalNamespace)
            writeString(frame.sourceFile)
            writeBoolean(frame.isStatic)
            writeString(frame.callKind)
        }

        fun writeFunction(fn: DynamoFunctionDecl) {
            writeString(fn.id)
            writeString(fn.name)
            writeList(fn.params) { writeParam(it) }
            writeType(fn.returnType)
            writeBoolean(fn.isAsync)
            writeBoolean(fn.isGenerator)
            writeList(fn.captureNames) { writeString(it) }
            writeInt(fn.captureIsByRef.size)
            for (b in fn.captureIsByRef) writeBoolean(b)
            writeList(fn.blocks) { writeBasicBlock(it) }
            writeList(fn.tryRegions) { writeTryRegion(it) }
            writeInt(fn.registerCount)
            writeList(fn.registerTypes) { writeType(it) }
            writeConstantPool(fn.constantPool)
            writeList(fn.icSlotNames) { writeString(it) }
            writeList(fn.nestedFunctions) { writeFunction(it) }
            writeNullable(fn.sourceSpan) { writeSourceSpan(it) }
            writeInt(fn.visibility.ordinal)
            writeBoolean(fn.isExported)
            writeList(fn.typeParameters) { writeString(it) }
            writeEffects(fn.effects)
            writeNullable(fn.reflection) { writeReflection(it) }
            writeNullable(fn.frameDescriptor) { writeStackFrame(it) }
            writeList(fn.annotations) { writeAnnotation(it) }
            writeNullableString(fn.docComment)
        }

        fun writeModifiers(mods: Set<DynamoModifier>) {
            writeInt(mods.size)
            for (m in mods) writeInt(m.ordinal)
        }

        fun writeField(field: DynamoFieldDecl) {
            writeString(field.name)
            writeType(field.type)
            writeInt(field.visibility.ordinal)
            writeModifiers(field.modifiers)
            writeAny(field.initialValue)
            writeBoolean(field.hasExplicitInitializer)
            writeNullableString(field.getterFunctionId)
            writeNullableString(field.setterFunctionId)
            writeList(field.annotations) { writeAnnotation(it) }
            writeBoolean(field.isOptional)
            writeNullable(field.reflection) { writeReflection(it) }
            writeNullableString(field.docComment)
        }

        fun writeConstructor(ctor: DynamoConstructorDecl) {
            writeInt(ctor.visibility.ordinal)
            writeFunction(ctor.function)
            writeInt(ctor.superArgCount)
            writeList(ctor.annotations) { writeAnnotation(it) }
        }

        fun writeMethod(method: DynamoMethodDecl) {
            writeString(method.name)
            writeInt(method.visibility.ordinal)
            writeModifiers(method.modifiers)
            writeFunction(method.function)
            writeList(method.annotations) { writeAnnotation(it) }
        }

        fun writeClass(cls: DynamoClassDecl) {
            writeString(cls.name)
            writeString(cls.packageName)
            writeNullableString(cls.superClass)
            writeList(cls.interfaces) { writeString(it) }
            writeModifiers(cls.modifiers)
            writeList(cls.typeParameters) { writeString(it) }
            writeList(cls.fields) { writeField(it) }
            writeList(cls.staticFields) { writeField(it) }
            writeList(cls.constructors) { writeConstructor(it) }
            writeList(cls.methods) { writeMethod(it) }
            writeList(cls.staticMethods) { writeMethod(it) }
            writeAnyMap(cls.constants)
            writeList(cls.annotations) { writeAnnotation(it) }
            writeNullable(cls.sourceSpan) { writeSourceSpan(it) }
            writeInt(cls.visibility.ordinal)
            writeBoolean(cls.isExported)
            writeList(cls.traits) { writeString(it) }
            writeList(cls.nestedClasses) { writeClass(it) }
            writeNullable(cls.reflection) { writeReflection(it) }
            writeNullableString(cls.docComment)
        }

        fun writeInterface(iface: DynamoInterfaceDecl) {
            writeString(iface.name)
            writeString(iface.packageName)
            writeList(iface.superInterfaces) { writeString(it) }
            writeList(iface.methods) { writeMethod(it) }
            writeAnyMap(iface.constants)
            writeList(iface.annotations) { writeAnnotation(it) }
            writeNullable(iface.sourceSpan) { writeSourceSpan(it) }
            writeInt(iface.visibility.ordinal)
            writeBoolean(iface.isExported)
            writeList(iface.typeParameters) { writeString(it) }
            writeList(iface.properties) { writeField(it) }
            writeNullable(iface.reflection) { writeReflection(it) }
            writeNullableString(iface.docComment)
        }

        fun writeEnumEntry(entry: DynamoEnumEntryDecl) {
            writeString(entry.name)
            writeAny(entry.backingValue)
        }

        fun writeEnum(en: DynamoEnumDecl) {
            writeString(en.name)
            writeString(en.packageName)
            writeNullable(en.backingType) { writeType(it) }
            writeList(en.interfaces) { writeString(it) }
            writeList(en.entries) { writeEnumEntry(it) }
            writeList(en.methods) { writeMethod(it) }
            writeList(en.staticMethods) { writeMethod(it) }
            writeAnyMap(en.constants)
            writeList(en.annotations) { writeAnnotation(it) }
            writeNullable(en.sourceSpan) { writeSourceSpan(it) }
            writeInt(en.visibility.ordinal)
            writeBoolean(en.isExported)
            writeNullable(en.reflection) { writeReflection(it) }
            writeNullableString(en.docComment)
        }

        fun writeExport(export: DynamoExportDecl) {
            writeString(export.exportedName)
            writeString(export.localSymbolName)
            writeInt(export.kind.ordinal)
            writeBoolean(export.isDefault)
        }

        fun writeReExport(reExport: DynamoReExportDecl) {
            writeString(reExport.fromModule)
            writeNullableString(reExport.exportedName)
            writeNullableString(reExport.localName)
            writeBoolean(reExport.isWildcard)
        }

        fun writeNamespace(ns: DynamoNamespaceDecl) {
            writeString(ns.name)
            writeString(ns.canonicalName)
            writeString(ns.originalName)
            writeList(ns.namespaces) { writeNamespace(it) }
            writeList(ns.classes) { writeClass(it) }
            writeList(ns.interfaces) { writeInterface(it) }
            writeList(ns.enums) { writeEnum(it) }
            writeList(ns.functions) { writeFunction(it) }
            writeAnyMap(ns.constants)
            writeList(ns.properties) { writeField(it) }
            writeList(ns.exports) { writeExport(it) }
            writeList(ns.reExports) { writeReExport(it) }
            writeNullableString(ns.docComment)
            writeNullable(ns.sourceSpan) { writeSourceSpan(it) }
        }

        fun writeModule(module: DynamoModule) {
            writeString(module.name)
            writeString(module.packageName)
            writeString(module.sourceFile)
            writeList(module.classes) { writeClass(it) }
            writeList(module.interfaces) { writeInterface(it) }
            writeList(module.enums) { writeEnum(it) }
            writeList(module.functions) { writeFunction(it) }
            writeNullable(module.topLevelInit) { writeFunction(it) }
            writeAnyMap(module.constants)
            writeList(module.exports) { writeString(it) }
            writeStringMap(module.metadata)
            writeList(module.namespaces) { writeNamespace(it) }
            writeList(module.exportDecls) { writeExport(it) }
            writeList(module.reExports) { writeReExport(it) }
            writeNullableString(module.sourceLanguage)
            writeNullableString(module.moduleFormat)
            writeNullable(module.reflectionMetadata) { writeReflection(it) }
            writeNullableString(module.defaultHooksFactoryFqn)
            writeList(module.compiledRegexPool) { writeRegexDescriptor(it) }
            writeList(module.formatTemplatePool) { writeFormatTemplate(it) }
            writeList(module.byteBlobs) { writeByteArray(it) }
            writeList(module.precompiledArtifactPool) { writePrecompiledArtifact(it) }
        }
    }

    private class ByteReader(private val buf: ByteArray) {
        private var pos = 0

        fun readByte(): Int {
            require(pos < buf.size) { "Unexpected EOF reading byte at $pos" }
            return buf[pos++].toInt() and 0xFF
        }

        fun readBoolean(): Boolean = readByte() != 0

        fun readInt(): Int {
            require(pos + 4 <= buf.size) { "Unexpected EOF reading int at $pos" }
            val b0 = buf[pos++].toInt() and 0xFF
            val b1 = buf[pos++].toInt() and 0xFF
            val b2 = buf[pos++].toInt() and 0xFF
            val b3 = buf[pos++].toInt() and 0xFF
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        fun readLong(): Long {
            require(pos + 8 <= buf.size) { "Unexpected EOF reading long at $pos" }
            var result = 0L
            for (i in 0 until 8) {
                result = (result shl 8) or (buf[pos++].toLong() and 0xFFL)
            }
            return result
        }

        fun readFloat(): Float = Float.fromBits(readInt())

        fun readDouble(): Double = Double.fromBits(readLong())

        fun readByteArray(): ByteArray {
            val size = readInt()
            require(size >= 0 && pos + size <= buf.size) { "Invalid byte array size $size at $pos" }
            val result = buf.copyOfRange(pos, pos + size)
            pos += size
            return result
        }

        fun readString(): String = readByteArray().decodeToString()

        fun readNullableString(): String? = if (readBoolean()) readString() else null

        inline fun <T> readList(readItem: () -> T): List<T> {
            val size = readInt()
            val list = ArrayList<T>(size)
            for (i in 0 until size) {
                list.add(readItem())
            }
            return list
        }

        inline fun <T> readNullable(readItem: () -> T): T? = if (readBoolean()) readItem() else null

        fun readStringMap(): Map<String, String> {
            val size = readInt()
            val map = LinkedHashMap<String, String>(size)
            for (i in 0 until size) {
                map[readString()] = readString()
            }
            return map
        }

        fun readStringIntMap(): Map<String, Int> {
            val size = readInt()
            val map = LinkedHashMap<String, Int>(size)
            for (i in 0 until size) {
                map[readString()] = readInt()
            }
            return map
        }

        fun readAnyMap(): Map<String, Any?> {
            val size = readInt()
            val map = LinkedHashMap<String, Any?>(size)
            for (i in 0 until size) {
                map[readString()] = readAny()
            }
            return map
        }

        fun readAny(): Any? = when (val tag = readByte()) {
            0 -> null
            1 -> readBoolean()
            2 -> readByte().toByte()
            3 -> readInt().toShort()
            4 -> readInt()
            5 -> readLong()
            6 -> readFloat()
            7 -> readDouble()
            8 -> readInt().toChar()
            9 -> readString()
            10 -> readByteArray()
            11 -> {
                val size = readInt()
                val list = ArrayList<Any?>(size)
                for (i in 0 until size) list.add(readAny())
                list
            }
            12 -> {
                val size = readInt()
                val map = LinkedHashMap<Any?, Any?>(size)
                for (i in 0 until size) map[readAny()] = readAny()
                map
            }
            else -> error("Unknown encoded value tag: $tag")
        }

        fun readType(): DynamoType = when (val tag = readByte()) {
            0 -> DynamoType.Void
            1 -> DynamoType.Bool
            2 -> DynamoType.I8
            3 -> DynamoType.U8
            4 -> DynamoType.I16
            5 -> DynamoType.I32
            6 -> DynamoType.I64
            7 -> DynamoType.F32
            8 -> DynamoType.F64
            9 -> DynamoType.Str
            10 -> DynamoType.Dynamic
            11 -> DynamoType.Ref(readString())
            12 -> DynamoType.GenericRef(readString(), readList { readType() })
            13 -> DynamoType.Union(readList { readType() })
            14 -> DynamoType.ArrayOf(readType())
            15 -> DynamoType.MapOf(readType(), readType())
            16 -> DynamoType.Tuple(readList { readType() })
            17 -> DynamoType.Nullable(readType())
            18 -> DynamoType.ByRef(readType())
            19 -> DynamoType.TypeVar(readString(), readList { readType() })
            20 -> DynamoType.FunctionType(readList { readType() }, readType(), readBoolean())
            else -> error("Unknown encoded DynamoType tag: $tag")
        }

        fun readSourceSpan() = DynamoSourceSpan(
            file = readString(),
            startLine = readInt(),
            startColumn = readInt(),
            endLine = readInt(),
            endColumn = readInt()
        )

        fun readReflection() = DynamoReflectionMetadata(
            originalName = readString(),
            canonicalName = readString(),
            originalNamespace = readString(),
            originalQualifiedName = readString(),
            docComment = readNullableString(),
            sourceLanguage = readNullableString(),
            attributes = readStringMap()
        )

        fun readAnnotation() = DynamoAnnotation(
            fqn = readString(),
            arguments = readAnyMap()
        )

        fun readRegexDescriptor() = DynamoRegexDescriptor(
            pattern = readString(),
            flags = readString(),
            dialect = DynamoRegexDialect.entries[readInt()],
            delimiter = readInt().toChar(),
            namedGroups = readStringIntMap()
        )

        fun readFormatTemplate() = DynamoFormatTemplateDescriptor(
            kind = DynamoFormatTemplateKind.entries[readInt()],
            rawPattern = readString(),
            segments = readList { readString() }
        )

        fun readPrecompiledArtifact() = DynamoPrecompiledArtifactDescriptor(
            kindTag = readString(),
            key = readString(),
            payload = readAnyMap(),
            binaryPayload = readByteArray()
        )

        fun readConstantPool(): DynamoConstantPool {
            val ints = LongArray(readInt()) { readLong() }
            val doubles = DoubleArray(readInt()) { readDouble() }
            val strings = Array(readInt()) { readString() }
            val symbols = Array(readInt()) { readString() }
            val blobs = Array(readInt()) { readByteArray() }
            val regexes = Array(readInt()) { readRegexDescriptor() }
            val templates = Array(readInt()) { readFormatTemplate() }
            val artifacts = Array(readInt()) { readPrecompiledArtifact() }
            return DynamoConstantPool(
                ints = ints,
                doubles = doubles,
                strings = strings,
                symbols = symbols,
                byteBlobs = blobs,
                regexDescriptors = regexes,
                formatTemplates = templates,
                precompiledArtifacts = artifacts
            )
        }

        fun readInstruction(): DynamoInstruction {
            val opcodeOrd = readInt()
            require(opcodeOrd in DynamoOpcode.entries.indices) { "Unknown DynamoOpcode ordinal: $opcodeOrd" }
            val dst = readInt()
            val srcA = readInt()
            val srcB = readInt()
            val srcC = readInt()
            val constIndex = readInt()
            val symbolIndex = readInt()
            val immLong = readLong()
            val immDouble = readDouble()
            val immBool = readBoolean()
            val icSlot = readInt()
            val targetBlock = readInt()
            val falseBlock = readInt()
            val predOrd = readInt()
            require(predOrd in DynamoCmpPredicate.entries.indices) { "Unknown DynamoCmpPredicate ordinal: $predOrd" }
            return DynamoInstruction(
                opcode = DynamoOpcode.entries[opcodeOrd],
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
                predicate = DynamoCmpPredicate.entries[predOrd],
                switchKeys = LongArray(readInt()) { readLong() },
                switchTargets = IntArray(readInt()) { readInt() },
                argRegs = IntArray(readInt()) { readInt() },
                typeArg = readNullable { readType() },
                line = readInt()
            )
        }

        fun readBasicBlock() = DynamoBasicBlock(
            id = readInt(),
            label = readString(),
            instructions = readList { readInstruction() }
        )

        fun readTryRegion() = DynamoTryRegion(
            tryStartBlock = readInt(),
            tryEndBlock = readInt(),
            catchBlock = readInt(),
            finallyBlock = readInt(),
            catchReg = readInt(),
            catchTypeFqn = readNullableString()
        )

        fun readParam() = DynamoParamDecl(
            name = readString(),
            type = readType(),
            defaultValueFunctionId = readNullableString(),
            isVariadic = readBoolean(),
            isByRef = readBoolean(),
            annotations = readList { readAnnotation() },
            defaultValue = readAny(),
            hasDefaultValue = readBoolean()
        )

        fun readEffects() = DynamoFunctionEffects(
            isPure = readBoolean(),
            isReadOnly = readBoolean(),
            isNoThrow = readBoolean(),
            isNoAlloc = readBoolean(),
            isLeaf = readBoolean(),
            isTailRecursive = readBoolean(),
            isInlineCandidate = readBoolean(),
            isNeverInline = readBoolean(),
            mayMutateGlobals = readBoolean(),
            mayEscapeArgs = readBoolean()
        )

        fun readStackFrame() = DynamoStackFrameDescriptor(
            canonicalId = readString(),
            originalClassName = readNullableString(),
            originalFunctionName = readString(),
            originalNamespace = readString(),
            sourceFile = readString(),
            isStatic = readBoolean(),
            callKind = readString()
        )

        fun readFunction(): DynamoFunctionDecl = DynamoFunctionDecl(
            id = readString(),
            name = readString(),
            params = readList { readParam() },
            returnType = readType(),
            isAsync = readBoolean(),
            isGenerator = readBoolean(),
            captureNames = readList { readString() },
            captureIsByRef = BooleanArray(readInt()) { readBoolean() },
            blocks = readList { readBasicBlock() },
            tryRegions = readList { readTryRegion() },
            registerCount = readInt(),
            registerTypes = readList { readType() },
            constantPool = readConstantPool(),
            icSlotNames = readList { readString() },
            nestedFunctions = readList { readFunction() },
            sourceSpan = readNullable { readSourceSpan() },
            visibility = DynamoVisibility.entries[readInt()],
            isExported = readBoolean(),
            typeParameters = readList { readString() },
            effects = readEffects(),
            reflection = readNullable { readReflection() },
            frameDescriptor = readNullable { readStackFrame() },
            annotations = readList { readAnnotation() },
            docComment = readNullableString()
        )

        fun readModifiers(): Set<DynamoModifier> {
            val count = readInt()
            val set = LinkedHashSet<DynamoModifier>(count)
            for (i in 0 until count) {
                set.add(DynamoModifier.entries[readInt()])
            }
            return set
        }

        fun readField() = DynamoFieldDecl(
            name = readString(),
            type = readType(),
            visibility = DynamoVisibility.entries[readInt()],
            modifiers = readModifiers(),
            initialValue = readAny(),
            hasExplicitInitializer = readBoolean(),
            getterFunctionId = readNullableString(),
            setterFunctionId = readNullableString(),
            annotations = readList { readAnnotation() },
            isOptional = readBoolean(),
            reflection = readNullable { readReflection() },
            docComment = readNullableString()
        )

        fun readConstructor() = DynamoConstructorDecl(
            visibility = DynamoVisibility.entries[readInt()],
            function = readFunction(),
            superArgCount = readInt(),
            annotations = readList { readAnnotation() }
        )

        fun readMethod() = DynamoMethodDecl(
            name = readString(),
            visibility = DynamoVisibility.entries[readInt()],
            modifiers = readModifiers(),
            function = readFunction(),
            annotations = readList { readAnnotation() }
        )

        fun readClass(): DynamoClassDecl = DynamoClassDecl(
            name = readString(),
            packageName = readString(),
            superClass = readNullableString(),
            interfaces = readList { readString() },
            modifiers = readModifiers(),
            typeParameters = readList { readString() },
            fields = readList { readField() },
            staticFields = readList { readField() },
            constructors = readList { readConstructor() },
            methods = readList { readMethod() },
            staticMethods = readList { readMethod() },
            constants = readAnyMap(),
            annotations = readList { readAnnotation() },
            sourceSpan = readNullable { readSourceSpan() },
            visibility = DynamoVisibility.entries[readInt()],
            isExported = readBoolean(),
            traits = readList { readString() },
            nestedClasses = readList { readClass() },
            reflection = readNullable { readReflection() },
            docComment = readNullableString()
        )

        fun readInterface() = DynamoInterfaceDecl(
            name = readString(),
            packageName = readString(),
            superInterfaces = readList { readString() },
            methods = readList { readMethod() },
            constants = readAnyMap(),
            annotations = readList { readAnnotation() },
            sourceSpan = readNullable { readSourceSpan() },
            visibility = DynamoVisibility.entries[readInt()],
            isExported = readBoolean(),
            typeParameters = readList { readString() },
            properties = readList { readField() },
            reflection = readNullable { readReflection() },
            docComment = readNullableString()
        )

        fun readEnumEntry() = DynamoEnumEntryDecl(
            name = readString(),
            backingValue = readAny()
        )

        fun readEnum() = DynamoEnumDecl(
            name = readString(),
            packageName = readString(),
            backingType = readNullable { readType() },
            interfaces = readList { readString() },
            entries = readList { readEnumEntry() },
            methods = readList { readMethod() },
            staticMethods = readList { readMethod() },
            constants = readAnyMap(),
            annotations = readList { readAnnotation() },
            sourceSpan = readNullable { readSourceSpan() },
            visibility = DynamoVisibility.entries[readInt()],
            isExported = readBoolean(),
            reflection = readNullable { readReflection() },
            docComment = readNullableString()
        )

        fun readExport() = DynamoExportDecl(
            exportedName = readString(),
            localSymbolName = readString(),
            kind = DynamoExportKind.entries[readInt()],
            isDefault = readBoolean()
        )

        fun readReExport() = DynamoReExportDecl(
            fromModule = readString(),
            exportedName = readNullableString(),
            localName = readNullableString(),
            isWildcard = readBoolean()
        )

        fun readNamespace(): DynamoNamespaceDecl = DynamoNamespaceDecl(
            name = readString(),
            canonicalName = readString(),
            originalName = readString(),
            namespaces = readList { readNamespace() },
            classes = readList { readClass() },
            interfaces = readList { readInterface() },
            enums = readList { readEnum() },
            functions = readList { readFunction() },
            constants = readAnyMap(),
            properties = readList { readField() },
            exports = readList { readExport() },
            reExports = readList { readReExport() },
            docComment = readNullableString(),
            sourceSpan = readNullable { readSourceSpan() }
        )

        fun readModule() = DynamoModule(
            name = readString(),
            packageName = readString(),
            sourceFile = readString(),
            classes = readList { readClass() },
            interfaces = readList { readInterface() },
            enums = readList { readEnum() },
            functions = readList { readFunction() },
            topLevelInit = readNullable { readFunction() },
            constants = readAnyMap(),
            exports = readList { readString() },
            metadata = readStringMap(),
            namespaces = readList { readNamespace() },
            exportDecls = readList { readExport() },
            reExports = readList { readReExport() },
            sourceLanguage = readNullableString(),
            moduleFormat = readNullableString(),
            reflectionMetadata = readNullable { readReflection() },
            defaultHooksFactoryFqn = readNullableString(),
            compiledRegexPool = readList { readRegexDescriptor() },
            formatTemplatePool = readList { readFormatTemplate() },
            byteBlobs = readList { readByteArray() },
            precompiledArtifactPool = readList { readPrecompiledArtifact() }
        )
    }
}
