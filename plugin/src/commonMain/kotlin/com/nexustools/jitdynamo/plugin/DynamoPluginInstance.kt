package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.spi.DynamoCompiledModule

/**
 * Live handle to a loaded and verified plugin generation.
 */
class DynamoPluginInstance(
    val manifest: DynamoPluginManifest,
    assets: Map<String, ByteArray>,
    val modules: Map<String, DynamoCompiledModule>,
    val hooks: SandboxedPluginRuntimeHooks,
    val generation: Long,
    val telemetry: DynamoPluginTelemetry
) : AutoCloseable {
    private val assetMap: Map<String, ByteArray> = assets.mapValues { (_, v) -> v.copyOf() }
    private val gate = PluginInvocationGate()

    val isClosed: Boolean
        get() = gate.isClosed

    val inFlightCalls: Int
        get() = gate.inFlightCount

    fun invokeEntrypoint(name: String, args: Array<Any?> = emptyArray()): Any? {
        ensureOpen()
        val entry = manifest.entrypoints.firstOrNull { it.name == name }
            ?: throw DynamoPluginException("Unknown entrypoint '$name' in plugin '${manifest.pluginId}'")
        return invokeFunction(entry.moduleName, entry.functionId, args)
    }

    suspend fun invokeEntrypointAsync(name: String, args: Array<Any?> = emptyArray()): Any? {
        ensureOpen()
        val entry = manifest.entrypoints.firstOrNull { it.name == name }
            ?: throw DynamoPluginException("Unknown entrypoint '$name' in plugin '${manifest.pluginId}'")
        return invokeFunctionAsync(entry.moduleName, entry.functionId, args)
    }

    fun invokeFunction(moduleName: String, functionIdOrName: String, args: Array<Any?> = emptyArray()): Any? {
        if (!gate.tryEnter()) {
            throw DynamoPluginException("Plugin '${manifest.pluginId}' (generation $generation) is closed")
        }
        try {
            val module = modules[moduleName]
                ?: throw DynamoPluginException("Unknown module '$moduleName' in plugin '${manifest.pluginId}'")
            hooks.resetInvocationBudget()
            telemetry.invocations++
            return module.invokeFunction(functionIdOrName, args)
        } finally {
            gate.exit()
        }
    }

    suspend fun invokeFunctionAsync(
        moduleName: String,
        functionIdOrName: String,
        args: Array<Any?> = emptyArray()
    ): Any? {
        if (!gate.tryEnter()) {
            throw DynamoPluginException("Plugin '${manifest.pluginId}' (generation $generation) is closed")
        }
        try {
            val module = modules[moduleName]
                ?: throw DynamoPluginException("Unknown module '$moduleName' in plugin '${manifest.pluginId}'")
            hooks.resetInvocationBudget()
            telemetry.invocations++
            return module.invokeFunction(functionIdOrName, args)
        } finally {
            gate.exit()
        }
    }

    fun readAsset(path: String): ByteArray? {
        ensureOpen()
        return assetMap[path]?.copyOf()
    }

    override fun close() {
        if (gate.isClosed) return
        gate.closeAndAwaitDrain()
        for (module in modules.values) {
            module.close()
        }
        hooks.close()
    }

    private fun ensureOpen() {
        if (gate.isClosed) {
            throw DynamoPluginException("Plugin '${manifest.pluginId}' (generation $generation) is closed")
        }
    }
}
