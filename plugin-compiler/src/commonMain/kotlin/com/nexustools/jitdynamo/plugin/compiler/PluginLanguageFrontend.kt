package com.nexustools.jitdynamo.plugin.compiler

/**
 * SPI interface implemented by each source language frontend that lowers plugin source code to Dynamo IR.
 */
interface PluginLanguageFrontend {
    val languageId: String
    val fileExtensions: Set<String>
    val astPluginId: String

    fun compileToIr(request: PluginCompileRequest): PluginFrontendIrResult
}
