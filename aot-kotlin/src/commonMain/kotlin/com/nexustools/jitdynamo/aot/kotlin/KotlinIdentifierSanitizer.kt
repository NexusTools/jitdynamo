package com.nexustools.jitdynamo.aot.kotlin

/**
 * Sanitizes IR symbols, package segments, type names, and string literals for valid KMP Kotlin source code.
 */
object KotlinIdentifierSanitizer {
    private val KOTLIN_HARD_KEYWORDS: Set<String> = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun",
        "if", "in", "interface", "is", "null", "object", "package", "return",
        "super", "this", "throw", "true", "try", "typealias", "typeof", "val",
        "var", "when", "while"
    )

    fun sanitizeIdentifier(raw: String): String {
        if (raw.isEmpty()) return "_unnamed"
        val sb = StringBuilder(raw.length + 2)
        if (raw[0] in '0'..'9') {
            sb.append('_')
        }
        for (i in raw.indices) {
            val ch = raw[i]
            val valid = if (i == 0 && raw[0] !in '0'..'9') isStartChar(ch) else isPartChar(ch)
            sb.append(if (valid) ch else '_')
        }
        val candidate = sb.toString()
        return if (candidate in KOTLIN_HARD_KEYWORDS) "`$candidate`" else candidate
    }

    fun sanitizeRawIdentifier(raw: String): String {
        val sanitized = sanitizeIdentifier(raw)
        return if (sanitized.startsWith('`') && sanitized.endsWith('`')) {
            "${sanitized.substring(1, sanitized.length - 1)}_"
        } else {
            sanitized
        }
    }

    fun sanitizeTypeName(raw: String): String = sanitizeRawIdentifier(raw)

    fun sanitizePackageName(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.split('.')
            .filter { it.isNotBlank() }
            .joinToString(".") { sanitizeIdentifier(it) }
    }

    fun sanitizeQualifiedTypeName(raw: String): String {
        val parts = raw.split('.').filter { it.isNotBlank() }
        if (parts.isEmpty()) return "_Unnamed"
        if (parts.size == 1) return sanitizeTypeName(parts[0])
        val pkg = parts.dropLast(1).joinToString(".") { sanitizeIdentifier(it) }
        val cls = sanitizeTypeName(parts.last())
        return "$pkg.$cls"
    }

    fun escapeStringLiteral(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '$' -> sb.append("\\$")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                else -> {
                    if (ch.code < 0x20 || ch.code == 0x7F) {
                        val hex = ch.code.toString(16).padStart(4, '0')
                        sb.append("\\u").append(hex)
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun isStartChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_'

    private fun isPartChar(ch: Char): Boolean =
        isStartChar(ch) || ch in '0'..'9'
}
