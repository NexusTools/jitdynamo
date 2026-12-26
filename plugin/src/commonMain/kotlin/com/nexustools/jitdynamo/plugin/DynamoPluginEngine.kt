package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeLimits
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeVerifier
import com.nexustools.jitdynamo.spi.DynamoCompiledModule

/**
 * Host engine that verifies, compiles, isolates, hot-reloads, and disposes `.jdp` plugin packages.
 */
class DynamoPluginEngine(
    val capabilityRegistry: DynamoCapabilityRegistry = DynamoCapabilityRegistry(),
    val backendAdapter: DynamoPluginBackendAdapter = InterpreterPluginBackendAdapter(),
    val signatureVerifier: DynamoPluginSignatureVerifier? = null,
    val requireSignature: Boolean = false,
    val bytecodeVerifier: DynamoBytecodeVerifier = DynamoBytecodeVerifier(),
    val bytecodeLimits: DynamoBytecodeLimits = DynamoBytecodeLimits()
) : AutoCloseable {
    private val instances = LinkedHashMap<String, DynamoPluginInstance>()
    private val generations = LinkedHashMap<String, Long>()
    private var closed = false

    fun loadPlugin(
        jdpBytes: ByteArray,
        grantedCapabilities: Set<String> = emptySet()
    ): DynamoPluginInstance {
        ensureOpen()
        val pkg = DynamoPluginCodec.decode(
            bytes = jdpBytes,
            signatureVerifier = signatureVerifier,
            requireSignature = requireSignature
        )
        val pluginId = pkg.manifest.pluginId
        if (instances.containsKey(pluginId)) {
            throw DynamoPluginException("Plugin '$pluginId' is already loaded; use reloadPlugin to replace it")
        }
        val nextGen = (generations[pluginId] ?: 0L) + 1L
        val instance = instantiatePackage(pkg, grantedCapabilities, nextGen)
        generations[pluginId] = nextGen
        instances[pluginId] = instance
        return instance
    }

    fun reloadPlugin(
        pluginId: String,
        jdpBytes: ByteArray,
        grantedCapabilities: Set<String> = emptySet()
    ): DynamoPluginInstance {
        ensureOpen()
        val pkg = DynamoPluginCodec.decode(
            bytes = jdpBytes,
            signatureVerifier = signatureVerifier,
            requireSignature = requireSignature
        )
        if (pkg.manifest.pluginId != pluginId) {
            throw DynamoPluginException(
                "Reload package pluginId '${pkg.manifest.pluginId}' does not match expected '$pluginId'"
            )
        }
        val nextGen = (generations[pluginId] ?: 0L) + 1L
        // Verify and compile the replacement generation BEFORE evicting the active instance.
        val nextInstance = instantiatePackage(pkg, grantedCapabilities, nextGen)
        val previous = instances.put(pluginId, nextInstance)
        generations[pluginId] = nextGen
        previous?.close()
        return nextInstance
    }

    fun unloadPlugin(pluginId: String): Boolean {
        val removed = instances.remove(pluginId) ?: return false
        removed.close()
        return true
    }

    fun getPlugin(pluginId: String): DynamoPluginInstance? = instances[pluginId]

    fun listPlugins(): List<DynamoPluginInstance> = instances.values.toList()

    override fun close() {
        if (closed) return
        closed = true
        val active = instances.values.toList()
        instances.clear()
        for (instance in active) {
            instance.close()
        }
    }

    private fun instantiatePackage(
        pkg: DynamoPluginPackage,
        grantedCapabilities: Set<String>,
        generation: Long
    ): DynamoPluginInstance {
        val manifest = pkg.manifest
        val declaredCapSet = LinkedHashSet<String>(
            manifest.requiredCapabilities.size + manifest.optionalCapabilities.size
        )
        declaredCapSet.addAll(manifest.requiredCapabilities)
        declaredCapSet.addAll(manifest.optionalCapabilities)

        if (!pkg.modules.containsKey(manifest.entryModule)) {
            throw DynamoPluginException(
                "Plugin '${manifest.pluginId}' missing entry module '${manifest.entryModule}'"
            )
        }

        val verifiedModules = LinkedHashMap<String, com.nexustools.jitdynamo.ir.DynamoModule>(pkg.modules.size)
        for ((moduleName, moduleBytes) in pkg.modules) {
            val module = bytecodeVerifier.verifyBytes(
                bytes = moduleBytes,
                profile = manifest.irProfile,
                limits = bytecodeLimits,
                declaredImports = declaredCapSet
            )
            verifiedModules[moduleName] = module
        }

        val telemetry = DynamoPluginTelemetry(
            generation = generation,
            backendName = backendAdapter.backendName
        )
        val hooks = SandboxedPluginRuntimeHooks(
            capabilityRegistry = capabilityRegistry,
            grantedCapabilities = grantedCapabilities.toSet(),
            limits = manifest.resourceLimits,
            telemetry = telemetry
        )
        val compiledModules = LinkedHashMap<String, DynamoCompiledModule>(verifiedModules.size)
        try {
            for ((moduleName, module) in verifiedModules) {
                val compiled = backendAdapter.compileModule(module, hooks, manifest.resourceLimits)
                compiledModules[moduleName] = compiled
            }
        } catch (t: Throwable) {
            for (compiled in compiledModules.values) {
                compiled.close()
            }
            hooks.close()
            throw t
        }
        return DynamoPluginInstance(
            manifest = manifest,
            assets = pkg.assets,
            modules = compiledModules,
            hooks = hooks,
            generation = generation,
            telemetry = telemetry
        )
    }

    private fun ensureOpen() {
        if (closed) {
            throw DynamoPluginException("DynamoPluginEngine is closed")
        }
    }
}
