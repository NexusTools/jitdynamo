package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.knode.opc.OpcPackage

/**
 * Helper for embedding, extracting, listing, and removing `.jdp` plugin packages and their
 * optional source files inside an [OpcPackage] container.
 *
 * Conventions:
 * - Compiled plugin archive: `/plugins/<pluginId>.jdp`
 * - Optional plugin sources: `/plugins/<pluginId>/src/<relativePath>`
 */
object PluginOpcContainerBridge {
    const val PLUGINS_PREFIX = "/plugins/"
    const val JDP_CONTENT_TYPE = "application/x-jitdynamo-plugin"
    const val SOURCE_CONTENT_TYPE = "text/plain; charset=utf-8"

    fun pluginPartUri(pluginId: String): String =
        "$PLUGINS_PREFIX${normalizePluginId(pluginId)}.jdp"

    fun pluginSourceUri(pluginId: String, relativePath: String): String {
        val cleanRel = relativePath.trim().replace('\\', '/').trimStart('/')
        require(cleanRel.isNotEmpty()) { "relativePath must not be blank" }
        return "$PLUGINS_PREFIX${normalizePluginId(pluginId)}/src/$cleanRel"
    }

    fun embedPlugin(
        opcPackage: OpcPackage,
        pluginId: String,
        jdpBytes: ByteArray,
        sources: Map<String, String> = emptyMap()
    ) {
        opcPackage.putBytesPart(pluginPartUri(pluginId), jdpBytes, JDP_CONTENT_TYPE)
        for ((relPath, sourceText) in sources) {
            opcPackage.putTextPart(pluginSourceUri(pluginId, relPath), sourceText, SOURCE_CONTENT_TYPE)
        }
    }

    fun extractPlugin(opcPackage: OpcPackage, pluginId: String): ByteArray =
        opcPackage.getBytesPart(pluginPartUri(pluginId))

    fun listEmbeddedPlugins(opcPackage: OpcPackage): List<String> =
        opcPackage.listParts()
            .filter { it.startsWith(PLUGINS_PREFIX) && it.endsWith(".jdp") && !it.removePrefix(PLUGINS_PREFIX).contains('/') }
            .map { it.removePrefix(PLUGINS_PREFIX).removeSuffix(".jdp") }
            .sorted()

    fun removePlugin(opcPackage: OpcPackage, pluginId: String): Boolean {
        val normalized = normalizePluginId(pluginId)
        val srcPrefix = "$PLUGINS_PREFIX$normalized/src/"
        var removed = opcPackage.removePart(pluginPartUri(normalized))
        for (partUri in opcPackage.listParts()) {
            if (partUri.startsWith(srcPrefix)) {
                opcPackage.removePart(partUri)
                removed = true
            }
        }
        return removed
    }

    private fun normalizePluginId(pluginId: String): String {
        val trimmed = pluginId.trim()
        require(trimmed.isNotEmpty()) { "pluginId must not be blank" }
        require(!trimmed.contains('/') && !trimmed.contains('\\')) { "pluginId must not contain path separators: '$pluginId'" }
        return trimmed
    }
}
