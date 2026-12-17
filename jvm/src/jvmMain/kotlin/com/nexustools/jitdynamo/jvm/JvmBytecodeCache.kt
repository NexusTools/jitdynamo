package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe bounded SHA-256 content-addressed cache of emitted JVM `.class` byte maps.
 */
class JvmBytecodeCache @JvmOverloads constructor(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    data class CacheEntry(
        val classBytes: Map<String, ByteArray>,
        val bindingsSnapshot: List<JvmHooksContext.FunctionBinding>,
        val topLevelInitFunctionId: String?,
        val optimizedModule: DynamoModule? = null
    )

    private val cacheLock = Any()
    private val entries = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > maxEntries
    }
    private val hitCounter = AtomicLong(0L)
    private val missCounter = AtomicLong(0L)

    init {
        require(maxEntries >= 0) { "maxEntries must be >= 0, got $maxEntries" }
    }

    val size: Int get() = synchronized(cacheLock) { entries.size }
    val hitCount: Long get() = hitCounter.get()
    val missCount: Long get() = missCounter.get()

    fun get(sha256Key: String): CacheEntry? {
        val hit = synchronized(cacheLock) { entries[sha256Key] }
        if (hit != null) {
            hitCounter.incrementAndGet()
        } else {
            missCounter.incrementAndGet()
        }
        return hit
    }

    fun getClassBytes(sha256Key: String): Map<String, ByteArray>? = get(sha256Key)?.classBytes

    fun put(sha256Key: String, entry: CacheEntry) {
        if (maxEntries <= 0) return
        synchronized(cacheLock) {
            entries[sha256Key] = entry
        }
    }

    fun putClassBytes(sha256Key: String, classBytes: Map<String, ByteArray>) {
        put(sha256Key, CacheEntry(classBytes, emptyList(), null))
    }

    fun evict(sha256Key: String): Boolean = synchronized(cacheLock) { entries.remove(sha256Key) != null }

    fun clear() {
        synchronized(cacheLock) {
            entries.clear()
        }
        hitCounter.set(0L)
        missCounter.set(0L)
    }

    @JvmOverloads
    fun computeModuleKey(
        module: DynamoModule,
        optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
        customPassIds: List<String> = emptyList(),
        dexCompatible: Boolean = false,
        intrinsicRegistryFingerprint: String = "",
        tier: DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest))
        out.writeInt(FORMAT_VERSION)
        out.writeInt(tier.ordinal)
        out.writeInt(optimizationLevel.ordinal)
        writeStringList(out, customPassIds)
        out.writeBoolean(dexCompatible)
        writeString(out, intrinsicRegistryFingerprint)

        writeString(out, module.name)
        writeString(out, module.packageName)
        writeString(out, module.sourceFile)
        writeSortedMap(out, module.constants)
        writeStringList(out, module.exports)
        writeSortedStringMap(out, module.metadata)
        writeNullableString(out, module.sourceLanguage)
        writeNullableString(out, module.moduleFormat)
        writeNullableString(out, module.defaultHooksFactoryFqn)

        out.writeInt(module.interfaces.size)
        for (iface in module.interfaces) writeInterface(out, iface)

        out.writeInt(module.classes.size)
        for (cls in module.classes) writeClass(out, cls)

        out.writeInt(module.enums.size)
        for (en in module.enums) writeEnum(out, en)

        out.writeInt(module.namespaces.size)
        for (ns in module.namespaces) writeNamespace(out, ns)

        out.writeInt(module.functions.size)
        for (fn in module.functions) writeFunction(out, fn)

        out.writeBoolean(module.topLevelInit != null)
        module.topLevelInit?.let { writeFunction(out, it) }

        out.writeInt(module.compiledRegexPool.size)
        for (r in module.compiledRegexPool) writeRegexDescriptor(out, r)

        out.writeInt(module.formatTemplatePool.size)
        for (f in module.formatTemplatePool) writeFormatTemplate(out, f)

        out.writeInt(module.byteBlobs.size)
        for (blob in module.byteBlobs) writeByteArray(out, blob)

        out.writeInt(module.precompiledArtifactPool.size)
        for (art in module.precompiledArtifactPool) writePrecompiledArtifact(out, art)

        out.flush()
        return digestBytesToHex(digest.digest())
    }

    fun computeFunctionKey(fn: DynamoFunctionDecl): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest))
        out.writeInt(FORMAT_VERSION)
        writeFunction(out, fn)
        out.flush()
        return digestBytesToHex(digest.digest())
    }

    private fun writeNamespace(out: DataOutputStream, ns: DynamoNamespaceDecl) {
        writeString(out, ns.name)
        writeString(out, ns.canonicalName)
        writeString(out, ns.originalName)
        out.writeInt(ns.namespaces.size)
        for (sub in ns.namespaces) writeNamespace(out, sub)
        out.writeInt(ns.interfaces.size)
        for (iface in ns.interfaces) writeInterface(out, iface)
        out.writeInt(ns.classes.size)
        for (cls in ns.classes) writeClass(out, cls)
        out.writeInt(ns.enums.size)
        for (en in ns.enums) writeEnum(out, en)
        out.writeInt(ns.functions.size)
        for (fn in ns.functions) writeFunction(out, fn)
        writeSortedMap(out, ns.constants)
        out.writeInt(ns.properties.size)
        for (p in ns.properties) writeField(out, p)
    }

    private fun writeInterface(out: DataOutputStream, iface: DynamoInterfaceDecl) {
        writeString(out, iface.name)
        writeString(out, iface.packageName)
        writeStringList(out, iface.superInterfaces)
        writeStringList(out, iface.typeParameters)
        out.writeInt(iface.visibility.ordinal)
        out.writeBoolean(iface.isExported)
        writeSortedMap(out, iface.constants)
        out.writeInt(iface.properties.size)
        for (p in iface.properties) writeField(out, p)
        writeAnnotations(out, iface.annotations)
        out.writeInt(iface.methods.size)
        for (m in iface.methods) writeMethod(out, m)
    }

    private fun writeClass(out: DataOutputStream, cls: DynamoClassDecl) {
        writeString(out, cls.name)
        writeString(out, cls.packageName)
        writeNullableString(out, cls.superClass)
        writeStringList(out, cls.interfaces)
        out.writeInt(cls.modifiers.size)
        for (mod in cls.modifiers.sortedBy { it.ordinal }) out.writeInt(mod.ordinal)
        out.writeInt(cls.visibility.ordinal)
        out.writeBoolean(cls.isExported)
        writeStringList(out, cls.typeParameters)
        out.writeInt(cls.fields.size)
        for (f in cls.fields) writeField(out, f)
        out.writeInt(cls.staticFields.size)
        for (sf in cls.staticFields) writeField(out, sf)
        out.writeInt(cls.constructors.size)
        for (c in cls.constructors) {
            out.writeInt(c.visibility.ordinal)
            out.writeInt(c.superArgCount)
            writeAnnotations(out, c.annotations)
            writeFunction(out, c.function)
        }
        out.writeInt(cls.methods.size)
        for (m in cls.methods) writeMethod(out, m)
        out.writeInt(cls.staticMethods.size)
        for (sm in cls.staticMethods) writeMethod(out, sm)
        writeSortedMap(out, cls.constants)
        writeAnnotations(out, cls.annotations)
        out.writeInt(cls.nestedClasses.size)
        for (nested in cls.nestedClasses) writeClass(out, nested)
    }

    private fun writeEnum(out: DataOutputStream, en: DynamoEnumDecl) {
        writeString(out, en.name)
        writeString(out, en.packageName)
        out.writeBoolean(en.backingType != null)
        en.backingType?.let { writeType(out, it) }
        writeStringList(out, en.interfaces)
        out.writeInt(en.visibility.ordinal)
        out.writeBoolean(en.isExported)
        out.writeInt(en.entries.size)
        for (e in en.entries) {
            writeString(out, e.name)
            writeAny(out, e.backingValue)
        }
        out.writeInt(en.methods.size)
        for (m in en.methods) writeMethod(out, m)
        out.writeInt(en.staticMethods.size)
        for (sm in en.staticMethods) writeMethod(out, sm)
        writeSortedMap(out, en.constants)
        writeAnnotations(out, en.annotations)
    }

    private fun writeField(out: DataOutputStream, f: DynamoFieldDecl) {
        writeString(out, f.name)
        writeType(out, f.type)
        out.writeInt(f.visibility.ordinal)
        out.writeInt(f.modifiers.size)
        for (mod in f.modifiers.sortedBy { it.ordinal }) out.writeInt(mod.ordinal)
        writeAny(out, f.initialValue)
        out.writeBoolean(f.hasExplicitInitializer)
        out.writeBoolean(f.isOptional)
        writeNullableString(out, f.getterFunctionId)
        writeNullableString(out, f.setterFunctionId)
        writeAnnotations(out, f.annotations)
    }

    private fun writeMethod(out: DataOutputStream, m: DynamoMethodDecl) {
        writeString(out, m.name)
        out.writeInt(m.visibility.ordinal)
        out.writeInt(m.modifiers.size)
        for (mod in m.modifiers.sortedBy { it.ordinal }) out.writeInt(mod.ordinal)
        writeAnnotations(out, m.annotations)
        writeFunction(out, m.function)
    }

    private fun writeFunction(out: DataOutputStream, fn: DynamoFunctionDecl) {
        writeString(out, fn.id)
        writeString(out, fn.name)
        out.writeInt(fn.visibility.ordinal)
        out.writeBoolean(fn.isExported)
        writeStringList(out, fn.typeParameters)
        writeAnnotations(out, fn.annotations)
        out.writeInt(fn.params.size)
        for (p in fn.params) {
            writeString(out, p.name)
            writeType(out, p.type)
            writeNullableString(out, p.defaultValueFunctionId)
            out.writeBoolean(p.isVariadic)
            out.writeBoolean(p.isByRef)
            out.writeBoolean(p.hasDefaultValue)
            writeAny(out, p.defaultValue)
            writeAnnotations(out, p.annotations)
        }
        writeType(out, fn.returnType)
        out.writeBoolean(fn.isAsync)
        out.writeBoolean(fn.isGenerator)
        writeStringList(out, fn.captureNames)
        out.writeInt(fn.captureIsByRef.size)
        for (b in fn.captureIsByRef) out.writeBoolean(b)
        out.writeInt(fn.registerCount)
        out.writeInt(fn.registerTypes.size)
        for (t in fn.registerTypes) writeType(out, t)

        out.writeInt(fn.constantPool.ints.size)
        for (v in fn.constantPool.ints) out.writeLong(v)
        out.writeInt(fn.constantPool.doubles.size)
        for (v in fn.constantPool.doubles) out.writeLong(java.lang.Double.doubleToRawLongBits(v))
        out.writeInt(fn.constantPool.strings.size)
        for (s in fn.constantPool.strings) writeString(out, s)
        out.writeInt(fn.constantPool.symbols.size)
        for (s in fn.constantPool.symbols) writeString(out, s)
        out.writeInt(fn.constantPool.byteBlobs.size)
        for (blob in fn.constantPool.byteBlobs) writeByteArray(out, blob)
        out.writeInt(fn.constantPool.regexDescriptors.size)
        for (r in fn.constantPool.regexDescriptors) writeRegexDescriptor(out, r)
        out.writeInt(fn.constantPool.formatTemplates.size)
        for (f in fn.constantPool.formatTemplates) writeFormatTemplate(out, f)
        out.writeInt(fn.constantPool.precompiledArtifacts.size)
        for (art in fn.constantPool.precompiledArtifacts) writePrecompiledArtifact(out, art)

        writeStringList(out, fn.icSlotNames)
        out.writeInt(fn.tryRegions.size)
        for (tr in fn.tryRegions) {
            out.writeInt(tr.tryStartBlock)
            out.writeInt(tr.tryEndBlock)
            out.writeInt(tr.catchBlock)
            out.writeInt(tr.finallyBlock)
            out.writeInt(tr.catchReg)
            writeNullableString(out, tr.catchTypeFqn)
        }

        out.writeInt(fn.blocks.size)
        for (b in fn.blocks) {
            out.writeInt(b.id)
            writeString(out, b.label)
            out.writeInt(b.instructions.size)
            for (instr in b.instructions) writeInstruction(out, instr)
        }

        out.writeInt(fn.nestedFunctions.size)
        for (nested in fn.nestedFunctions) writeFunction(out, nested)
    }

    private fun writeRegexDescriptor(out: DataOutputStream, r: DynamoRegexDescriptor) {
        writeString(out, r.pattern)
        writeString(out, r.flags)
        out.writeInt(r.dialect.ordinal)
        out.writeChar(r.delimiter.code)
        out.writeInt(r.namedGroups.size)
        for (k in r.namedGroups.keys.sorted()) {
            writeString(out, k)
            out.writeInt(r.namedGroups.getValue(k))
        }
    }

    private fun writeFormatTemplate(out: DataOutputStream, f: DynamoFormatTemplateDescriptor) {
        out.writeInt(f.kind.ordinal)
        writeString(out, f.rawPattern)
        writeStringList(out, f.segments)
    }

    private fun writePrecompiledArtifact(out: DataOutputStream, art: DynamoPrecompiledArtifactDescriptor) {
        writeString(out, art.kindTag)
        writeString(out, art.key)
        writeSortedMap(out, art.payload)
        writeByteArray(out, art.binaryPayload)
    }

    private fun writeInstruction(out: DataOutputStream, instr: DynamoInstruction) {
        out.writeInt(instr.opcode.ordinal)
        out.writeInt(instr.dst)
        out.writeInt(instr.srcA)
        out.writeInt(instr.srcB)
        out.writeInt(instr.srcC)
        out.writeInt(instr.constIndex)
        out.writeInt(instr.symbolIndex)
        out.writeLong(instr.immLong)
        out.writeLong(java.lang.Double.doubleToRawLongBits(instr.immDouble))
        out.writeBoolean(instr.immBool)
        out.writeInt(instr.icSlot)
        out.writeInt(instr.targetBlock)
        out.writeInt(instr.falseBlock)
        out.writeInt(instr.predicate.ordinal)
        out.writeInt(instr.switchKeys.size)
        for (k in instr.switchKeys) out.writeLong(k)
        out.writeInt(instr.switchTargets.size)
        for (t in instr.switchTargets) out.writeInt(t)
        out.writeInt(instr.argRegs.size)
        for (r in instr.argRegs) out.writeInt(r)
        out.writeBoolean(instr.typeArg != null)
        instr.typeArg?.let { writeType(out, it) }
        out.writeInt(instr.line)
    }

    private fun writeType(out: DataOutputStream, type: DynamoType) {
        when (type) {
            DynamoType.Void -> out.writeByte(0)
            DynamoType.Bool -> out.writeByte(1)
            DynamoType.I32 -> out.writeByte(2)
            DynamoType.I64 -> out.writeByte(3)
            DynamoType.F64 -> out.writeByte(4)
            DynamoType.Str -> out.writeByte(5)
            DynamoType.Dynamic -> out.writeByte(6)
            is DynamoType.Ref -> {
                out.writeByte(7)
                writeString(out, type.fqn)
            }
            is DynamoType.ArrayOf -> {
                out.writeByte(8)
                writeType(out, type.elementType)
            }
            is DynamoType.Nullable -> {
                out.writeByte(9)
                writeType(out, type.inner)
            }
            is DynamoType.ByRef -> {
                out.writeByte(10)
                writeType(out, type.inner)
            }
            is DynamoType.FunctionType -> {
                out.writeByte(11)
                out.writeInt(type.paramTypes.size)
                for (p in type.paramTypes) writeType(out, p)
                writeType(out, type.returnType)
                out.writeBoolean(type.isAsync)
            }
            DynamoType.I8 -> out.writeByte(12)
            DynamoType.U8 -> out.writeByte(13)
            DynamoType.I16 -> out.writeByte(14)
            DynamoType.F32 -> out.writeByte(15)
            is DynamoType.GenericRef -> {
                out.writeByte(16)
                writeString(out, type.fqn)
                out.writeInt(type.typeArguments.size)
                for (arg in type.typeArguments) writeType(out, arg)
            }
            is DynamoType.Union -> {
                out.writeByte(17)
                out.writeInt(type.types.size)
                for (t in type.types) writeType(out, t)
            }
            is DynamoType.MapOf -> {
                out.writeByte(18)
                writeType(out, type.keyType)
                writeType(out, type.valueType)
            }
            is DynamoType.Tuple -> {
                out.writeByte(19)
                out.writeInt(type.elements.size)
                for (e in type.elements) writeType(out, e)
            }
            is DynamoType.TypeVar -> {
                out.writeByte(20)
                writeString(out, type.name)
                out.writeInt(type.upperBounds.size)
                for (b in type.upperBounds) writeType(out, b)
            }
        }
    }

    private fun writeAnnotations(out: DataOutputStream, annotations: List<DynamoAnnotation>) {
        out.writeInt(annotations.size)
        for (ann in annotations) {
            writeString(out, ann.fqn)
            writeSortedMap(out, ann.arguments)
        }
    }

    private fun writeSortedMap(out: DataOutputStream, map: Map<String, Any?>) {
        out.writeInt(map.size)
        for (k in map.keys.sorted()) {
            writeString(out, k)
            writeAny(out, map[k])
        }
    }

    private fun writeSortedStringMap(out: DataOutputStream, map: Map<String, String>) {
        out.writeInt(map.size)
        for (k in map.keys.sorted()) {
            writeString(out, k)
            writeString(out, map.getValue(k))
        }
    }

    private fun writeStringList(out: DataOutputStream, list: List<String>) {
        out.writeInt(list.size)
        for (s in list) writeString(out, s)
    }

    private fun writeByteArray(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun writeAny(out: DataOutputStream, value: Any?) {
        when (value) {
            null -> out.writeByte(0)
            is Boolean -> { out.writeByte(1); out.writeBoolean(value) }
            is Byte -> { out.writeByte(2); out.writeByte(value.toInt()) }
            is Short -> { out.writeByte(3); out.writeShort(value.toInt()) }
            is Int -> { out.writeByte(4); out.writeInt(value) }
            is Long -> { out.writeByte(5); out.writeLong(value) }
            is Float -> { out.writeByte(6); out.writeInt(java.lang.Float.floatToRawIntBits(value)) }
            is Double -> { out.writeByte(7); out.writeLong(java.lang.Double.doubleToRawLongBits(value)) }
            is String -> { out.writeByte(8); writeString(out, value) }
            is ByteArray -> { out.writeByte(10); writeByteArray(out, value) }
            is DynamoAnnotation -> {
                out.writeByte(11)
                writeString(out, value.fqn)
                writeSortedMap(out, value.arguments)
            }
            is List<*> -> {
                out.writeByte(12)
                out.writeInt(value.size)
                for (item in value) writeAny(out, item)
            }
            else -> { out.writeByte(9); writeString(out, value.toString()) }
        }
    }

    private fun writeString(out: DataOutputStream, str: String) {
        val bytes = str.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun writeNullableString(out: DataOutputStream, str: String?) {
        out.writeBoolean(str != null)
        if (str != null) writeString(out, str)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 1024
        private const val FORMAT_VERSION = 3

        fun sha256Hex(bytes: ByteArray): String =
            digestBytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun digestBytesToHex(digest: ByteArray): String {
            val chars = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val b = digest[i].toInt() and 0xFF
                chars[i * 2] = hex[b ushr 4]
                chars[i * 2 + 1] = hex[b and 0x0F]
            }
            return String(chars)
        }
    }
}
