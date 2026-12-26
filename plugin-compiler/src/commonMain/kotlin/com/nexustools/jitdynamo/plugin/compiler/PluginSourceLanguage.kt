package com.nexustools.jitdynamo.plugin.compiler

/**
 * Supported source languages for compiling sandboxed `.jdp` plugins.
 */
enum class PluginSourceLanguage(
    val languageId: String,
    val fileExtensions: Set<String>,
    val mimeType: String
) {
    TYPESCRIPT("typescript", setOf("ts", "mts", "cts"), "text/typescript"),
    PYTHON("python", setOf("py", "pyi"), "text/x-python"),
    C("c", setOf("c", "h"), "text/x-c"),
    CPP("cpp", setOf("cpp", "cc", "cxx", "hpp", "hh", "hxx"), "text/x-c++"),
    CSHARP("csharp", setOf("cs"), "text/x-csharp"),
    CUSTOM("custom", emptySet(), "application/octet-stream");

    companion object {
        fun fromLanguageId(id: String): PluginSourceLanguage? {
            val normalized = id.trim().lowercase()
            return entries.firstOrNull { it.languageId == normalized }
        }

        fun fromFileName(fileName: String): PluginSourceLanguage? {
            val dot = fileName.lastIndexOf('.')
            if (dot < 0 || dot == fileName.lastIndex) return null
            val ext = fileName.substring(dot + 1).lowercase()
            return entries.firstOrNull { ext in it.fileExtensions }
        }
    }
}
