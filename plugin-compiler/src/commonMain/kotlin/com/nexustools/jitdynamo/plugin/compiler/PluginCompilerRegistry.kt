package com.nexustools.jitdynamo.plugin.compiler

/**
 * Registry of [PluginLanguageFrontend] implementations keyed by `languageId` and file extension.
 */
class PluginCompilerRegistry(
    frontends: List<PluginLanguageFrontend> = emptyList()
) {
    private val byLanguageId = LinkedHashMap<String, PluginLanguageFrontend>()
    private val byExtension = LinkedHashMap<String, PluginLanguageFrontend>()

    init {
        for (frontend in frontends) {
            register(frontend)
        }
    }

    fun register(frontend: PluginLanguageFrontend) {
        val id = frontend.languageId.trim().lowercase()
        require(id.isNotEmpty()) { "Frontend languageId must not be blank" }
        byLanguageId[id] = frontend
        for (ext in frontend.fileExtensions) {
            val normalizedExt = ext.trim().lowercase().removePrefix(".")
            if (normalizedExt.isNotEmpty()) {
                byExtension[normalizedExt] = frontend
            }
        }
    }

    fun registerAlias(languageId: String, frontend: PluginLanguageFrontend) {
        val id = languageId.trim().lowercase()
        require(id.isNotEmpty()) { "Alias languageId must not be blank" }
        byLanguageId[id] = frontend
    }

    fun findByLanguageId(languageId: String): PluginLanguageFrontend? =
        byLanguageId[languageId.trim().lowercase()]

    fun findByExtension(extension: String): PluginLanguageFrontend? =
        byExtension[extension.trim().lowercase().removePrefix(".")]

    fun findForFileName(fileName: String): PluginLanguageFrontend? {
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.lastIndex) return null
        return findByExtension(fileName.substring(dot + 1))
    }

    fun registeredLanguages(): List<String> =
        byLanguageId.keys.toList()

    fun registeredFrontends(): List<PluginLanguageFrontend> =
        byLanguageId.values.toList()

    companion object {
        fun createDefault(): PluginCompilerRegistry = PluginCompilerRegistry().apply {
            register(com.nexustools.jitdynamo.plugin.compiler.typescript.TypeScriptPluginCompiler())
            register(com.nexustools.jitdynamo.plugin.compiler.python.PythonPluginCompiler())
            val ccpp = com.nexustools.jitdynamo.plugin.compiler.ccpp.CCppPluginCompiler()
            register(ccpp)
            registerAlias("c", ccpp)
            register(com.nexustools.jitdynamo.plugin.compiler.csharp.CSharpPluginCompiler())
        }
    }
}
