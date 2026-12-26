package com.nexustools.jitdynamo.plugin.compiler

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeOptions
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeVerifier
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeWriter
import com.nexustools.jitdynamo.bytecode.DynamoIrProfile
import com.nexustools.jitdynamo.ir.DynamoIrVerificationException
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.plugin.DynamoPluginCodec
import com.nexustools.jitdynamo.plugin.DynamoPluginManifest
import com.nexustools.jitdynamo.plugin.DynamoPluginPackage
import com.nexustools.knode.nulllogger.NullLogger

/**
 * Unified compilation orchestrator that runs a matching [PluginLanguageFrontend], validates
 * entrypoints and capabilities against an optional [HostSdkDescriptor], optimizes IR via
 * [DynamoOptimizationPipeline], verifies bytecode under [DynamoIrProfile.SANDBOXED_PLUGIN],
 * encodes `.dynbc` modules, and packages them into a `.jdp` container via [DynamoPluginCodec].
 */
class UnifiedPluginCompiler(
    val registry: PluginCompilerRegistry = PluginCompilerRegistry.createDefault(),
    private val verifier: DynamoBytecodeVerifier = DynamoBytecodeVerifier()
) {
    private val logger = NullLogger("jitdynamo", "plugin-compiler")

    fun compile(request: PluginCompileRequest): PluginCompileResult {
        val diagnostics = ArrayList<PluginCompilerDiagnostic>()
        val frontend = registry.findByLanguageId(request.languageId)
            ?: return PluginCompileResult(
                success = false,
                diagnostics = listOf(
                    PluginCompilerDiagnostic(
                        severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                        code = "NO_FRONTEND",
                        message = "No PluginLanguageFrontend registered for language '${request.languageId}'"
                    )
                )
            )

        logger.debug("Compiling plugin '${request.pluginId}' using frontend '${frontend.languageId}'")
        val irResult = frontend.compileToIr(request)
        diagnostics.addAll(irResult.diagnostics)
        if (irResult.hasErrors) {
            return PluginCompileResult(success = false, diagnostics = diagnostics)
        }

        if (irResult.modules.isEmpty()) {
            diagnostics.add(
                PluginCompilerDiagnostic(
                    severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                    code = "EMPTY_MODULES",
                    message = "Frontend '${frontend.languageId}' produced no IR modules for plugin '${request.pluginId}'"
                )
            )
            return PluginCompileResult(success = false, diagnostics = diagnostics)
        }

        val requiredCaps = request.requestedCapabilities + irResult.discoveredCapabilities
        request.hostSdk?.let { sdk ->
            validateAgainstSdk(sdk, irResult, requiredCaps, diagnostics)
            if (diagnostics.any { it.isError }) {
                return PluginCompileResult(success = false, diagnostics = diagnostics)
            }
        }

        val pipeline = DynamoOptimizationPipeline(level = request.optimizationLevel)
        val bytecodeOptions = DynamoBytecodeOptions(includeDebugInfo = request.includeDebugInfo)
        val compiledModules = LinkedHashMap<String, ByteArray>(irResult.modules.size)

        for (module in irResult.modules) {
            val optimized = pipeline.optimizeModule(module)
            try {
                verifier.verifyModule(
                    module = optimized,
                    profile = DynamoIrProfile.SANDBOXED_PLUGIN
                )
            } catch (e: DynamoIrVerificationException) {
                diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                        code = "BYTECODE_VERIFY_FAILED",
                        message = e.message ?: "Bytecode verification failed for module '${optimized.name}'"
                    )
                )
                return PluginCompileResult(success = false, diagnostics = diagnostics)
            }
            compiledModules[optimized.name] = DynamoBytecodeWriter.writeModule(optimized, bytecodeOptions)
        }

        val entryModuleName = if (compiledModules.containsKey(request.entryModule)) {
            request.entryModule
        } else {
            compiledModules.keys.first()
        }

        val manifest = DynamoPluginManifest(
            pluginId = request.pluginId,
            displayName = request.displayName,
            version = request.version,
            abiVersion = request.abiVersion,
            entryModule = entryModuleName,
            entrypoints = irResult.entrypoints,
            requiredCapabilities = requiredCaps,
            optionalCapabilities = request.optionalCapabilities,
            contributionJson = irResult.contributionJson.ifBlank { request.contributionJson },
            resourceLimits = request.resourceLimits,
            irProfile = DynamoIrProfile.SANDBOXED_PLUGIN,
            sourceLanguage = request.languageId,
            pluginKind = request.pluginKind,
            hostSdkId = request.hostSdk?.sdkId ?: "",
            hostSdkVersion = request.hostSdk?.sdkVersion ?: "",
            parameterSchemaJson = irResult.parameterSchemaJson.ifBlank { request.parameterSchemaJson }
        )

        val pkg = DynamoPluginPackage(
            manifest = manifest,
            modules = compiledModules,
            assets = request.assets
        )
        val jdpBytes = DynamoPluginCodec.encode(pkg)

        logger.debug("Compiled plugin '${request.pluginId}' (${jdpBytes.size} bytes, ${compiledModules.size} modules)")
        return PluginCompileResult(
            success = true,
            diagnostics = diagnostics,
            pluginPackage = pkg,
            jdpBytes = jdpBytes
        )
    }

    private fun validateAgainstSdk(
        sdk: HostSdkDescriptor,
        irResult: PluginFrontendIrResult,
        requiredCapabilities: Set<String>,
        diagnostics: MutableList<PluginCompilerDiagnostic>
    ) {
        for (cap in requiredCapabilities) {
            if (!isCapabilityDeclaredBySdk(cap, sdk.capabilities)) {
                diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                        code = "UNKNOWN_CAPABILITY",
                        message = "Capability '$cap' is not declared by host SDK '${sdk.sdkId}'"
                    )
                )
            }
        }

        val exportedNames = irResult.entrypoints.map { it.name }.toSet()
        for (contract in sdk.entrypoints) {
            if (contract.required && contract.name !in exportedNames) {
                diagnostics.add(
                    PluginCompilerDiagnostic(
                        severity = PluginCompilerDiagnostic.SEVERITY_ERROR,
                        code = "MISSING_ENTRYPOINT",
                        message = "Required entrypoint '${contract.name}' for host SDK '${sdk.sdkId}' was not exported"
                    )
                )
            }
        }
    }

    private fun isCapabilityDeclaredBySdk(
        capability: String,
        sdkCapabilities: List<HostCapabilityDescriptor>
    ): Boolean {
        if (sdkCapabilities.any { it.capabilityId == capability }) return true
        val parts = capability.split("::")
        if (parts.size == 3 && parts[0] == "cap") {
            val ns = parts[1]
            val op = parts[2]
            val nsCap = "cap::$ns"
            val nsWildcard = "cap::$ns::*"
            return sdkCapabilities.any { desc ->
                desc.capabilityId == nsCap ||
                    desc.capabilityId == nsWildcard ||
                    (desc.capabilityId == ns && desc.findOperation(op) != null)
            }
        }
        return false
    }
}
