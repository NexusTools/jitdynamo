package com.nexustools.jitdynamo.aot.java

/**
 * Sanitizes IR symbols, package segments, type names, and string literals for valid Java 11+ source code.
 */
object JavaIdentifierSanitizer {
    private val JAVA_KEYWORDS: Set<String> = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
        "class", "const", "continue", "default", "do", "double", "else", "enum",
        "extends", "final", "finally", "float", "for", "goto", "if", "implements",
        "import", "instanceof", "int", "interface", "long", "native", "new", "package",
        "private", "protected", "public", "return", "short", "static", "strictfp",
        "super", "switch", "synchronized", "this", "throw", "throws", "transient",
        "try", "void", "volatile", "while", "_", "true", "false", "null", "var",
        "yield", "record", "sealed", "permits"
    )

    fun sanitizeIdentifier(raw: String): String {
        if (raw.isEmpty()) return "_unnamed"
        val sb = StringBuilder(raw.length + 2)
        if (raw[0] in '0'..'9') {
            sb.append('_')
        }
        for (i in raw.indices) {
            val ch = raw[i]
            val valid = if (i == 0 && raw[0] !in '0'..'9') isJavaStartChar(ch) else isJavaPartChar(ch)
            sb.append(if (valid) ch else '_')
        }
        val candidate = sb.toString()
        return if (candidate in JAVA_KEYWORDS) "${candidate}_" else candidate
    }

    fun sanitizeTypeName(raw: String): String = sanitizeIdentifier(raw)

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
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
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

    private fun isJavaStartChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '$'

    private fun isJavaPartChar(ch: Char): Boolean =
        isJavaStartChar(ch) || ch in '0'..'9'
}
