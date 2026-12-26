package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.bytecode.DynamoIrProfile
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Pure-Kotlin `.jdp` v1.1 binary container encoder and bounds-checked, SHA-256-verified decoder.
 * Backward-compatible with v1.0 packages.
 */
object DynamoPluginCodec {
    private val MAGIC = byteArrayOf(0x4A, 0x44, 0x50, 0x31) // "JDP1"
    private const val MAJOR_VERSION = 1
    private const val MINOR_VERSION = 1
    private const val HEADER_SIZE = 16 // 4 magic + 2 major + 2 minor + 4 flags + 4 sectionCount

    private const val SECTION_MANIFEST = 1
    private const val SECTION_MODULES = 2
    private const val SECTION_ASSETS = 3
    private const val SECTION_INTEGRITY = 4

    private const val FLAG_SIGNED = 1

    private const val TYPE_VOID = 0
    private const val TYPE_BOOL = 1
    private const val TYPE_I8 = 2
    private const val TYPE_U8 = 3
    private const val TYPE_I16 = 4
    private const val TYPE_I32 = 5
    private const val TYPE_I64 = 6
    private const val TYPE_F32 = 7
    private const val TYPE_F64 = 8
    private const val TYPE_STR = 9
    private const val TYPE_DYNAMIC = 10
    private const val TYPE_REF = 11
    private const val TYPE_GENERIC_REF = 12
    private const val TYPE_UNION = 13
    private const val TYPE_ARRAY_OF = 14
    private const val TYPE_MAP_OF = 15
    private const val TYPE_TUPLE = 16
    private const val TYPE_NULLABLE = 17
    private const val TYPE_BY_REF = 18
    private const val TYPE_TYPE_VAR = 19
    private const val TYPE_FUNCTION_TYPE = 20

    private const val MAX_TYPE_DEPTH = 64

    fun encode(
        pkg: DynamoPluginPackage,
        signer: ((ByteArray) -> Pair<String?, ByteArray>)? = null
    ): ByteArray {
        val manifestBytes = encodeManifest(pkg.manifest)
        val modulesBytes = encodeByteMap(pkg.modules)
        val assetsBytes = encodeByteMap(pkg.assets)

        val preliminaryFlags = if (signer != null || pkg.signature.isNotEmpty()) FLAG_SIGNED else 0
        val prefix = ByteWriter(HEADER_SIZE + 24 + manifestBytes.size + modulesBytes.size + assetsBytes.size)
        prefix.writeBytes(MAGIC)
        prefix.writeU16(MAJOR_VERSION)
        prefix.writeU16(MINOR_VERSION)
        prefix.writeI32(preliminaryFlags)
        prefix.writeI32(4) // MANIFEST, MODULES, ASSETS, INTEGRITY

        writeSection(prefix, SECTION_MANIFEST, manifestBytes)
        writeSection(prefix, SECTION_MODULES, modulesBytes)
        writeSection(prefix, SECTION_ASSETS, assetsBytes)

        val signedPrefixBytes = prefix.toByteArray()
        val digest = DynamoPluginSha256.digest(signedPrefixBytes)

        val resolvedKeyId: String?
        val resolvedSig: ByteArray
        if (signer != null) {
            val pair = signer(digest.copyOf())
            resolvedKeyId = pair.first
            resolvedSig = pair.second
        } else {
            resolvedKeyId = pkg.signerKeyId
            resolvedSig = pkg.signature
        }

        val integrityWriter = ByteWriter(64 + resolvedSig.size)
        integrityWriter.writeBytes(digest)
        integrityWriter.writeNullableUtf8(resolvedKeyId)
        integrityWriter.writeByteArray(resolvedSig)
        val integrityBytes = integrityWriter.toByteArray()

        val out = ByteWriter(signedPrefixBytes.size + 8 + integrityBytes.size)
        out.writeBytes(signedPrefixBytes)
        writeSection(out, SECTION_INTEGRITY, integrityBytes)
        return out.toByteArray()
    }

    fun decode(
        bytes: ByteArray,
        signatureVerifier: DynamoPluginSignatureVerifier? = null,
        requireSignature: Boolean = false,
        maxBytes: Int = 64 * 1024 * 1024
    ): DynamoPluginPackage {
        if (maxBytes <= 0) {
            throw DynamoPluginException("maxBytes must be > 0 (was $maxBytes)")
        }
        if (bytes.size > maxBytes) {
            throw DynamoPluginException("Plugin package size ${bytes.size} exceeds maxBytes $maxBytes")
        }
        if (bytes.size < HEADER_SIZE) {
            throw DynamoPluginException("Plugin package truncated: ${bytes.size} < $HEADER_SIZE bytes")
        }

        val reader = ByteReader(bytes, 0, bytes.size)
        for (i in MAGIC.indices) {
            if (reader.readU8() != MAGIC[i].toInt()) {
                throw DynamoPluginException("Invalid plugin package magic header (expected JDP1)")
            }
        }
        val major = reader.readU16()
        val minor = reader.readU16()
        if (major != MAJOR_VERSION || minor > MINOR_VERSION) {
            throw DynamoPluginException("Unsupported plugin package version $major.$minor")
        }
        val flags = reader.readI32()
        val sectionCount = reader.readI32()
        if (sectionCount < 4 || sectionCount > 16) {
            throw DynamoPluginException("Invalid plugin section count: $sectionCount")
        }

        var manifestRange: SectionRange? = null
        var modulesRange: SectionRange? = null
        var assetsRange: SectionRange? = null
        var integrityRange: SectionRange? = null
        var integritySectionHeaderOffset = -1

        for (s in 0 until sectionCount) {
            val sectionStart = reader.position
            val sectionId = reader.readI32()
            val sectionLen = reader.readI32()
            if (sectionLen < 0 || sectionLen > reader.remaining) {
                throw DynamoPluginException(
                    "Section $sectionId length $sectionLen out of bounds (remaining=${reader.remaining})"
                )
            }
            val dataOffset = reader.position
            val range = SectionRange(dataOffset, sectionLen)
            when (sectionId) {
                SECTION_MANIFEST -> {
                    if (manifestRange != null) throw DynamoPluginException("Duplicate MANIFEST section")
                    manifestRange = range
                }
                SECTION_MODULES -> {
                    if (modulesRange != null) throw DynamoPluginException("Duplicate MODULES section")
                    modulesRange = range
                }
                SECTION_ASSETS -> {
                    if (assetsRange != null) throw DynamoPluginException("Duplicate ASSETS section")
                    assetsRange = range
                }
                SECTION_INTEGRITY -> {
                    if (integrityRange != null) throw DynamoPluginException("Duplicate INTEGRITY section")
                    integrityRange = range
                    integritySectionHeaderOffset = sectionStart
                }
                else -> throw DynamoPluginException("Unknown plugin section id: $sectionId")
            }
            reader.skip(sectionLen)
        }

        if (reader.remaining != 0) {
            throw DynamoPluginException("Unexpected trailing bytes in plugin package: ${reader.remaining}")
        }

        val mRange = manifestRange ?: throw DynamoPluginException("Missing MANIFEST section")
        val modRange = modulesRange ?: throw DynamoPluginException("Missing MODULES section")
        val aRange = assetsRange ?: throw DynamoPluginException("Missing ASSETS section")
        val iRange = integrityRange ?: throw DynamoPluginException("Missing INTEGRITY section")

        if (integritySectionHeaderOffset < HEADER_SIZE ||
            integritySectionHeaderOffset + 8 + iRange.length != bytes.size
        ) {
            throw DynamoPluginException("INTEGRITY section must be the final section in the plugin package")
        }

        val integrityReader = ByteReader(bytes, iRange.offset, iRange.length)
        if (integrityReader.remaining < 32) {
            throw DynamoPluginException("INTEGRITY section truncated: missing 32-byte SHA-256 digest")
        }
        val expectedDigest = integrityReader.readBytes(32)
        val signerKeyId = integrityReader.readNullableUtf8()
        val signature = integrityReader.readByteArray()
        if (integrityReader.remaining != 0) {
            throw DynamoPluginException("Unexpected trailing bytes in INTEGRITY section")
        }

        val actualDigest = DynamoPluginSha256.digest(bytes, 0, integritySectionHeaderOffset)
        if (!actualDigest.contentEquals(expectedDigest)) {
            throw DynamoPluginException("Plugin package SHA-256 digest mismatch")
        }

        val hasSignature = signature.isNotEmpty()
        if ((flags and FLAG_SIGNED) != 0 && !hasSignature && requireSignature) {
            throw DynamoPluginException("Plugin package declares signed flag but signature is empty")
        }
        if (requireSignature && !hasSignature) {
            throw DynamoPluginException("Plugin package signature is required but missing")
        }
        if (hasSignature || requireSignature) {
            if (signatureVerifier == null) {
                if (requireSignature) {
                    throw DynamoPluginException("No DynamoPluginSignatureVerifier configured to verify required signature")
                }
            } else {
                val ok = signatureVerifier.verify(actualDigest.copyOf(), signature.copyOf(), signerKeyId)
                if (!ok) {
                    throw DynamoPluginException("Plugin package signature verification failed")
                }
            }
        }

        val manifest = decodeManifest(ByteReader(bytes, mRange.offset, mRange.length), minor)
        val modules = decodeByteMap(ByteReader(bytes, modRange.offset, modRange.length))
        val assets = decodeByteMap(ByteReader(bytes, aRange.offset, aRange.length))

        return DynamoPluginPackage(
            manifest = manifest,
            modules = modules,
            assets = assets,
            sha256Digest = actualDigest,
            signature = signature,
            signerKeyId = signerKeyId
        )
    }

    private fun writeSection(writer: ByteWriter, id: Int, payload: ByteArray) {
        writer.writeI32(id)
        writer.writeI32(payload.size)
        writer.writeBytes(payload)
    }

    private fun encodeManifest(manifest: DynamoPluginManifest): ByteArray {
        val w = ByteWriter(256)
        w.writeUtf8(manifest.pluginId)
        w.writeUtf8(manifest.displayName)
        w.writeUtf8(manifest.version)
        w.writeI32(manifest.abiVersion)
        w.writeUtf8(manifest.entryModule)
        w.writeUtf8(manifest.sourceLanguage)
        w.writeUtf8(manifest.contributionJson)
        w.writeU8(manifest.irProfile.ordinal)

        w.writeI32(manifest.resourceLimits.maxLinearMemoryBytes)
        w.writeI64(manifest.resourceLimits.maxLoopFuel)
        w.writeI32(manifest.resourceLimits.maxCallDepth)
        w.writeI64(manifest.resourceLimits.maxExecutionTimeMs)

        val sortedReq = manifest.requiredCapabilities.sorted()
        w.writeI32(sortedReq.size)
        for (cap in sortedReq) w.writeUtf8(cap)

        val sortedOpt = manifest.optionalCapabilities.sorted()
        w.writeI32(sortedOpt.size)
        for (cap in sortedOpt) w.writeUtf8(cap)

        w.writeI32(manifest.entrypoints.size)
        for (ep in manifest.entrypoints) {
            w.writeUtf8(ep.name)
            w.writeUtf8(ep.moduleName)
            w.writeUtf8(ep.functionId)
            w.writeI32(ep.paramTypes.size)
            for (pt in ep.paramTypes) {
                encodeType(w, pt, 0)
            }
            encodeType(w, ep.returnType, 0)
        }
        w.writeUtf8(manifest.pluginKind)
        w.writeUtf8(manifest.hostSdkId)
        w.writeUtf8(manifest.hostSdkVersion)
        w.writeUtf8(manifest.parameterSchemaJson)
        return w.toByteArray()
    }

    private fun decodeManifest(r: ByteReader, minorVersion: Int): DynamoPluginManifest {
        val pluginId = r.readUtf8()
        val displayName = r.readUtf8()
        val version = r.readUtf8()
        val abiVersion = r.readI32()
        val entryModule = r.readUtf8()
        val sourceLanguage = r.readUtf8()
        val contributionJson = r.readUtf8()
        val profileOrdinal = r.readU8()
        val profiles = DynamoIrProfile.entries
        if (profileOrdinal !in profiles.indices) {
            throw DynamoPluginException("Invalid DynamoIrProfile ordinal: $profileOrdinal")
        }
        val irProfile = profiles[profileOrdinal]

        val maxLinearMemoryBytes = r.readI32()
        val maxLoopFuel = r.readI64()
        val maxCallDepth = r.readI32()
        val maxExecutionTimeMs = r.readI64()
        val limits = try {
            DynamoPluginResourceLimits(
                maxLinearMemoryBytes = maxLinearMemoryBytes,
                maxLoopFuel = maxLoopFuel,
                maxCallDepth = maxCallDepth,
                maxExecutionTimeMs = maxExecutionTimeMs
            )
        } catch (e: IllegalArgumentException) {
            throw DynamoPluginException("Invalid resource limits in manifest: ${e.message}", e)
        }

        val reqCount = r.readCount("requiredCapabilities")
        val reqCaps = LinkedHashSet<String>(reqCount)
        for (i in 0 until reqCount) reqCaps.add(r.readUtf8())

        val optCount = r.readCount("optionalCapabilities")
        val optCaps = LinkedHashSet<String>(optCount)
        for (i in 0 until optCount) optCaps.add(r.readUtf8())

        val epCount = r.readCount("entrypoints")
        val entrypoints = ArrayList<DynamoPluginEntrypoint>(epCount)
        for (i in 0 until epCount) {
            val name = r.readUtf8()
            val moduleName = r.readUtf8()
            val functionId = r.readUtf8()
            val paramCount = r.readCount("paramTypes")
            val params = ArrayList<DynamoType>(paramCount)
            for (p in 0 until paramCount) params.add(decodeType(r, 0))
            val ret = decodeType(r, 0)
            entrypoints.add(DynamoPluginEntrypoint(name, moduleName, functionId, params, ret))
        }
        val pluginKind: String
        val hostSdkId: String
        val hostSdkVersion: String
        val parameterSchemaJson: String
        if (minorVersion >= 1) {
            pluginKind = r.readUtf8()
            hostSdkId = r.readUtf8()
            hostSdkVersion = r.readUtf8()
            parameterSchemaJson = r.readUtf8()
        } else {
            pluginKind = "generic"
            hostSdkId = ""
            hostSdkVersion = ""
            parameterSchemaJson = ""
        }
        if (r.remaining != 0) {
            throw DynamoPluginException("Unexpected trailing bytes in MANIFEST section")
        }
        return try {
            DynamoPluginManifest(
                pluginId = pluginId,
                displayName = displayName,
                version = version,
                abiVersion = abiVersion,
                entryModule = entryModule,
                entrypoints = entrypoints,
                requiredCapabilities = reqCaps,
                optionalCapabilities = optCaps,
                contributionJson = contributionJson,
                resourceLimits = limits,
                irProfile = irProfile,
                sourceLanguage = sourceLanguage,
                pluginKind = pluginKind,
                hostSdkId = hostSdkId,
                hostSdkVersion = hostSdkVersion,
                parameterSchemaJson = parameterSchemaJson
            )
        } catch (e: IllegalArgumentException) {
            throw DynamoPluginException("Invalid plugin manifest: ${e.message}", e)
        }
    }

    private fun encodeByteMap(map: Map<String, ByteArray>): ByteArray {
        val w = ByteWriter(64 + map.values.sumOf { it.size + 16 })
        val keys = map.keys.sorted()
        w.writeI32(keys.size)
        for (k in keys) {
            w.writeUtf8(k)
            w.writeByteArray(map.getValue(k))
        }
        return w.toByteArray()
    }

    private fun decodeByteMap(r: ByteReader): Map<String, ByteArray> {
        val count = r.readCount("mapEntries")
        val out = LinkedHashMap<String, ByteArray>(count)
        for (i in 0 until count) {
            val key = r.readUtf8()
            val value = r.readByteArray()
            if (out.containsKey(key)) {
                throw DynamoPluginException("Duplicate entry key '$key' in plugin section")
            }
            out[key] = value
        }
        if (r.remaining != 0) {
            throw DynamoPluginException("Unexpected trailing bytes in map section")
        }
        return out
    }

    private fun encodeType(w: ByteWriter, type: DynamoType, depth: Int) {
        if (depth > MAX_TYPE_DEPTH) {
            throw DynamoPluginException("DynamoType nesting exceeds max depth $MAX_TYPE_DEPTH")
        }
        when (type) {
            DynamoType.Void -> w.writeU8(TYPE_VOID)
            DynamoType.Bool -> w.writeU8(TYPE_BOOL)
            DynamoType.I8 -> w.writeU8(TYPE_I8)
            DynamoType.U8 -> w.writeU8(TYPE_U8)
            DynamoType.I16 -> w.writeU8(TYPE_I16)
            DynamoType.I32 -> w.writeU8(TYPE_I32)
            DynamoType.I64 -> w.writeU8(TYPE_I64)
            DynamoType.F32 -> w.writeU8(TYPE_F32)
            DynamoType.F64 -> w.writeU8(TYPE_F64)
            DynamoType.Str -> w.writeU8(TYPE_STR)
            DynamoType.Dynamic -> w.writeU8(TYPE_DYNAMIC)
            is DynamoType.Ref -> {
                w.writeU8(TYPE_REF)
                w.writeUtf8(type.fqn)
            }
            is DynamoType.GenericRef -> {
                w.writeU8(TYPE_GENERIC_REF)
                w.writeUtf8(type.fqn)
                w.writeI32(type.typeArguments.size)
                for (arg in type.typeArguments) encodeType(w, arg, depth + 1)
            }
            is DynamoType.Union -> {
                w.writeU8(TYPE_UNION)
                w.writeI32(type.types.size)
                for (t in type.types) encodeType(w, t, depth + 1)
            }
            is DynamoType.ArrayOf -> {
                w.writeU8(TYPE_ARRAY_OF)
                encodeType(w, type.elementType, depth + 1)
            }
            is DynamoType.MapOf -> {
                w.writeU8(TYPE_MAP_OF)
                encodeType(w, type.keyType, depth + 1)
                encodeType(w, type.valueType, depth + 1)
            }
            is DynamoType.Tuple -> {
                w.writeU8(TYPE_TUPLE)
                w.writeI32(type.elements.size)
                for (el in type.elements) encodeType(w, el, depth + 1)
            }
            is DynamoType.Nullable -> {
                w.writeU8(TYPE_NULLABLE)
                encodeType(w, type.inner, depth + 1)
            }
            is DynamoType.ByRef -> {
                w.writeU8(TYPE_BY_REF)
                encodeType(w, type.inner, depth + 1)
            }
            is DynamoType.TypeVar -> {
                w.writeU8(TYPE_TYPE_VAR)
                w.writeUtf8(type.name)
                w.writeI32(type.upperBounds.size)
                for (b in type.upperBounds) encodeType(w, b, depth + 1)
            }
            is DynamoType.FunctionType -> {
                w.writeU8(TYPE_FUNCTION_TYPE)
                w.writeU8(if (type.isAsync) 1 else 0)
                w.writeI32(type.paramTypes.size)
                for (p in type.paramTypes) encodeType(w, p, depth + 1)
                encodeType(w, type.returnType, depth + 1)
            }
        }
    }

    private fun decodeType(r: ByteReader, depth: Int): DynamoType {
        if (depth > MAX_TYPE_DEPTH) {
            throw DynamoPluginException("DynamoType nesting exceeds max depth $MAX_TYPE_DEPTH")
        }
        return when (val tag = r.readU8()) {
            TYPE_VOID -> DynamoType.Void
            TYPE_BOOL -> DynamoType.Bool
            TYPE_I8 -> DynamoType.I8
            TYPE_U8 -> DynamoType.U8
            TYPE_I16 -> DynamoType.I16
            TYPE_I32 -> DynamoType.I32
            TYPE_I64 -> DynamoType.I64
            TYPE_F32 -> DynamoType.F32
            TYPE_F64 -> DynamoType.F64
            TYPE_STR -> DynamoType.Str
            TYPE_DYNAMIC -> DynamoType.Dynamic
            TYPE_REF -> DynamoType.Ref(r.readUtf8())
            TYPE_GENERIC_REF -> {
                val fqn = r.readUtf8()
                val count = r.readCount("typeArguments")
                val args = ArrayList<DynamoType>(count)
                for (i in 0 until count) args.add(decodeType(r, depth + 1))
                DynamoType.GenericRef(fqn, args)
            }
            TYPE_UNION -> {
                val count = r.readCount("unionTypes")
                val types = ArrayList<DynamoType>(count)
                for (i in 0 until count) types.add(decodeType(r, depth + 1))
                DynamoType.Union(types)
            }
            TYPE_ARRAY_OF -> DynamoType.ArrayOf(decodeType(r, depth + 1))
            TYPE_MAP_OF -> {
                val k = decodeType(r, depth + 1)
                val v = decodeType(r, depth + 1)
                DynamoType.MapOf(k, v)
            }
            TYPE_TUPLE -> {
                val count = r.readCount("tupleElements")
                val els = ArrayList<DynamoType>(count)
                for (i in 0 until count) els.add(decodeType(r, depth + 1))
                DynamoType.Tuple(els)
            }
            TYPE_NULLABLE -> DynamoType.Nullable(decodeType(r, depth + 1))
            TYPE_BY_REF -> DynamoType.ByRef(decodeType(r, depth + 1))
            TYPE_TYPE_VAR -> {
                val name = r.readUtf8()
                val count = r.readCount("upperBounds")
                val bounds = ArrayList<DynamoType>(count)
                for (i in 0 until count) bounds.add(decodeType(r, depth + 1))
                DynamoType.TypeVar(name, bounds)
            }
            TYPE_FUNCTION_TYPE -> {
                val isAsync = r.readU8() != 0
                val count = r.readCount("functionParamTypes")
                val params = ArrayList<DynamoType>(count)
                for (i in 0 until count) params.add(decodeType(r, depth + 1))
                val ret = decodeType(r, depth + 1)
                DynamoType.FunctionType(params, ret, isAsync)
            }
            else -> throw DynamoPluginException("Unknown DynamoType tag in manifest: $tag")
        }
    }

    private class SectionRange(val offset: Int, val length: Int)

    private class ByteWriter(initialCapacity: Int = 128) {
        private var buf = ByteArray(initialCapacity.coerceAtLeast(16))
        private var size = 0

        private fun ensure(extra: Int) {
            val needed = size + extra
            if (needed <= buf.size) return
            var next = buf.size
            while (next < needed) {
                next = if (next <= Int.MAX_VALUE / 2) next * 2 else Int.MAX_VALUE
            }
            buf = buf.copyOf(next)
        }

        fun writeU8(value: Int) {
            ensure(1)
            buf[size++] = value.toByte()
        }

        fun writeU16(value: Int) {
            ensure(2)
            buf[size++] = (value ushr 8).toByte()
            buf[size++] = value.toByte()
        }

        fun writeI32(value: Int) {
            ensure(4)
            buf[size++] = (value ushr 24).toByte()
            buf[size++] = (value ushr 16).toByte()
            buf[size++] = (value ushr 8).toByte()
            buf[size++] = value.toByte()
        }

        fun writeI64(value: Long) {
            ensure(8)
            buf[size++] = (value ushr 56).toByte()
            buf[size++] = (value ushr 48).toByte()
            buf[size++] = (value ushr 40).toByte()
            buf[size++] = (value ushr 32).toByte()
            buf[size++] = (value ushr 24).toByte()
            buf[size++] = (value ushr 16).toByte()
            buf[size++] = (value ushr 8).toByte()
            buf[size++] = value.toByte()
        }

        fun writeBytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buf, destinationOffset = size)
            size += data.size
        }

        fun writeByteArray(data: ByteArray) {
            writeI32(data.size)
            writeBytes(data)
        }

        fun writeUtf8(value: String) {
            val encoded = value.encodeToByteArray()
            writeI32(encoded.size)
            writeBytes(encoded)
        }

        fun writeNullableUtf8(value: String?) {
            if (value == null) {
                writeI32(-1)
            } else {
                writeUtf8(value)
            }
        }

        fun toByteArray(): ByteArray = buf.copyOf(size)
    }

    private class ByteReader(
        private val data: ByteArray,
        startOffset: Int,
        length: Int
    ) {
        var position: Int = startOffset
            private set
        private val limit: Int = startOffset + length

        val remaining: Int
            get() = limit - position

        private fun requireRemaining(count: Int) {
            if (count < 0 || count > remaining) {
                throw DynamoPluginException("Unexpected end of plugin package (need $count bytes, remaining=$remaining)")
            }
        }

        fun skip(count: Int) {
            requireRemaining(count)
            position += count
        }

        fun readU8(): Int {
            requireRemaining(1)
            return data[position++].toInt() and 0xFF
        }

        fun readU16(): Int {
            requireRemaining(2)
            val b0 = data[position++].toInt() and 0xFF
            val b1 = data[position++].toInt() and 0xFF
            return (b0 shl 8) or b1
        }

        fun readI32(): Int {
            requireRemaining(4)
            val b0 = data[position++].toInt() and 0xFF
            val b1 = data[position++].toInt() and 0xFF
            val b2 = data[position++].toInt() and 0xFF
            val b3 = data[position++].toInt() and 0xFF
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        fun readI64(): Long {
            val hi = readI32().toLong() and 0xFFFFFFFFL
            val lo = readI32().toLong() and 0xFFFFFFFFL
            return (hi shl 32) or lo
        }

        fun readCount(label: String): Int {
            val count = readI32()
            if (count < 0 || count > remaining) {
                throw DynamoPluginException("Invalid $label count $count (remaining=$remaining)")
            }
            return count
        }

        fun readBytes(length: Int): ByteArray {
            requireRemaining(length)
            val out = data.copyOfRange(position, position + length)
            position += length
            return out
        }

        fun readByteArray(): ByteArray {
            val length = readI32()
            if (length < 0 || length > remaining) {
                throw DynamoPluginException("Invalid byte array length $length (remaining=$remaining)")
            }
            return readBytes(length)
        }

        fun readUtf8(): String {
            val length = readI32()
            if (length < 0 || length > remaining) {
                throw DynamoPluginException("Invalid UTF-8 string length $length (remaining=$remaining)")
            }
            val start = position
            position += length
            return data.decodeToString(start, position)
        }

        fun readNullableUtf8(): String? {
            val length = readI32()
            if (length == -1) return null
            if (length < 0 || length > remaining) {
                throw DynamoPluginException("Invalid nullable UTF-8 string length $length (remaining=$remaining)")
            }
            val start = position
            position += length
            return data.decodeToString(start, position)
        }
    }
}
