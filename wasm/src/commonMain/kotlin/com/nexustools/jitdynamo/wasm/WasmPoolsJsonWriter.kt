package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Pure-Kotlin JSON serializer for [WasmModuleArtifact] constant pools, inline-cache descriptors,
 * and per-function metadata consumed by `WkWebViewBootstrapScript`'s `seedPools`.
 */
internal object WasmPoolsJsonWriter {
    private const val BASE64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun write(artifact: WasmModuleArtifact): String {
        val sb = StringBuilder(1024)
        sb.append('{')

        sb.append("\"stringPool\":")
        appendStringArray(sb, artifact.stringPool)

        sb.append(",\"symbolPool\":")
        appendStringArray(sb, artifact.symbolPool)

        sb.append(",\"byteBlobPool\":[")
        for (i in artifact.byteBlobPool.indices) {
            if (i > 0) sb.append(',')
            appendJsonString(sb, encodeBase64(artifact.byteBlobPool[i]))
        }
        sb.append(']')

        sb.append(",\"typePool\":[")
        for (i in artifact.typePool.indices) {
            if (i > 0) sb.append(',')
            appendTypeDescriptor(sb, artifact.typePool[i])
        }
        sb.append(']')

        sb.append(",\"icDescriptors\":[")
        for (i in artifact.icDescriptors.indices) {
            if (i > 0) sb.append(',')
            val ic = artifact.icDescriptors[i]
            sb.append("{\"functionId\":")
            appendJsonString(sb, ic.functionId)
            sb.append(",\"slotName\":")
            appendJsonString(sb, ic.slotName)
            sb.append('}')
        }
        sb.append(']')

        sb.append(",\"functions\":[")
        for (i in artifact.functions.indices) {
            if (i > 0) sb.append(',')
            val fn = artifact.functions[i]
            val decl = fn.declaration
            val firstType = decl.params.firstOrNull()?.type
            val passArenaParam = firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
            sb.append("{\"id\":")
            appendJsonString(sb, fn.id)
            sb.append(",\"name\":")
            appendJsonString(sb, fn.name)
            sb.append(",\"exportName\":")
            appendJsonString(sb, fn.exportName)
            sb.append(",\"paramKinds\":")
            appendStringArray(sb, fn.paramKinds.map { it.name })
            sb.append(",\"returnKind\":")
            if (fn.returnKind != null) appendJsonString(sb, fn.returnKind.name) else sb.append("null")
            sb.append(",\"passArenaParam\":").append(passArenaParam)
            sb.append(",\"hasSuspendedSyscalls\":").append(fn.hasSuspendedSyscalls)
            sb.append(",\"captureNames\":")
            appendStringArray(sb, decl.captureNames)
            sb.append(",\"captureIsByRef\":[")
            for (j in decl.captureIsByRef.indices) {
                if (j > 0) sb.append(',')
                sb.append(decl.captureIsByRef[j])
            }
            sb.append(']')
            sb.append(",\"nestedFunctionIds\":")
            appendStringArray(sb, decl.nestedFunctions.map { it.id })
            sb.append(",\"regexDescriptors\":[")
            for (j in decl.constantPool.regexDescriptors.indices) {
                if (j > 0) sb.append(',')
                val r = decl.constantPool.regexDescriptors[j]
                sb.append("{\"pattern\":")
                appendJsonString(sb, r.pattern)
                sb.append(",\"flags\":")
                appendJsonString(sb, r.flags)
                sb.append('}')
            }
            sb.append(']')
            sb.append(",\"formatTemplates\":")
            appendStringArray(sb, decl.constantPool.formatTemplates.map { it.toString() })
            sb.append(",\"precompiledArtifacts\":")
            appendStringArray(sb, decl.constantPool.precompiledArtifacts.map { it.toString() })
            sb.append('}')
        }
        sb.append(']')

        sb.append(",\"usesLinearMemory\":").append(artifact.usesLinearMemory)
        sb.append(",\"usesExcGlobals\":").append(artifact.usesExcGlobals)
        sb.append(",\"usesFuelGlobal\":").append(artifact.usesFuelGlobal)
        sb.append(",\"usesCooperativeSyscalls\":").append(artifact.usesCooperativeSyscalls)
        sb.append('}')
        return sb.toString()
    }

    private fun appendTypeDescriptor(sb: StringBuilder, type: DynamoType) {
        val kind = type::class.simpleName ?: "Unknown"
        sb.append("{\"kind\":")
        appendJsonString(sb, kind)
        sb.append(",\"name\":")
        appendJsonString(sb, type.toString())
        sb.append('}')
    }

    private fun appendStringArray(sb: StringBuilder, items: List<String>) {
        sb.append('[')
        for (i in items.indices) {
            if (i > 0) sb.append(',')
            appendJsonString(sb, items[i])
        }
        sb.append(']')
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in value.indices) {
            when (val ch = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    val hex = ch.code.toString(16)
                    for (pad in hex.length until 4) sb.append('0')
                    sb.append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    internal fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i++].toInt() and 0xFF
            val hasB1 = i < bytes.size
            val b1 = if (hasB1) bytes[i++].toInt() and 0xFF else 0
            val hasB2 = i < bytes.size
            val b2 = if (hasB2) bytes[i++].toInt() and 0xFF else 0
            val triplet = (b0 shl 16) or (b1 shl 8) or b2
            out.append(BASE64_CHARS[(triplet ushr 18) and 0x3F])
            out.append(BASE64_CHARS[(triplet ushr 12) and 0x3F])
            out.append(if (hasB1) BASE64_CHARS[(triplet ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) BASE64_CHARS[triplet and 0x3F] else '=')
        }
        return out.toString()
    }
}
