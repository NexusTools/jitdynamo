package com.nexustools.jitdynamo.aot.js

/**
 * Deterministic sanitizer that maps arbitrary IR symbols to valid JavaScript identifiers.
 */
object JsIdentifierSanitizer {
    private val reservedKeywords = setOf(
        "await", "break", "case", "catch", "class", "const", "continue", "debugger",
        "default", "delete", "do", "else", "enum", "export", "extends", "false",
        "finally", "for", "function", "if", "import", "in", "instanceof", "let",
        "new", "null", "return", "super", "switch", "this", "throw", "true",
        "try", "typeof", "var", "void", "while", "with", "yield",
        "implements", "interface", "package", "private", "protected", "public", "static",
        "arguments", "eval"
    )

    fun sanitize(raw: String, prefix: String = "_"): String {
        if (raw.isEmpty()) return "${prefix}empty"
        val sb = StringBuilder(raw.length + 4)
        for (i in raw.indices) {
            val ch = raw[i]
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '$' -> sb.append(ch)
                ch in '0'..'9' -> {
                    if (i == 0) sb.append(prefix)
                    sb.append(ch)
                }
                else -> sb.append('_')
            }
        }
        val candidate = sb.toString()
        return if (candidate in reservedKeywords || candidate.startsWith("__dynamo")) {
            "${prefix}$candidate"
        } else {
            candidate
        }
    }

    fun stringLiteral(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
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
                    if (ch.code < 0x20 || ch == '\u2028' || ch == '\u2029') {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
