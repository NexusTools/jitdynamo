package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.plugin.DynamoPluginBackendAdapter
import com.nexustools.jitdynamo.plugin.DynamoPluginResourceLimits
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.wasm.IosWasmDynamoEngine

/**
 * [DynamoPluginBackendAdapter] backed by [IosWasmDynamoEngine] on iOS/iPadOS.
 */
class IosWasmPluginBackendAdapter(
    private val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
) : DynamoPluginBackendAdapter {
    override val backendName: String = "ios-wasm"

    override val supportsAsyncInvocation: Boolean = true

    override fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule {
        val maxPages = maxOf(1, ((limits.maxLinearMemoryBytes + 65535L) / 65536L).toInt())
        val engine = IosWasmDynamoEngine(
            optimizationLevel = optimizationLevel,
            initialMemoryPages = minOf(16, maxPages),
            maxMemoryPages = maxPages,
            loopFuelLimit = limits.maxLoopFuel
        )
        return engine.compileModule(module, hooks, module.name)
    }

    override suspend fun compileModuleAsync(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule {
        val maxPages = maxOf(1, ((limits.maxLinearMemoryBytes + 65535L) / 65536L).toInt())
        val engine = IosWasmDynamoEngine(
            optimizationLevel = optimizationLevel,
            initialMemoryPages = minOf(16, maxPages),
            maxMemoryPages = maxPages,
            loopFuelLimit = limits.maxLoopFuel
        )
        return engine.compileModuleAsync(module, hooks, module.name)
    }
}
