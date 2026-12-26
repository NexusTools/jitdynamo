package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.js.WebDynamoEngine
import com.nexustools.jitdynamo.plugin.DynamoPluginBackendAdapter
import com.nexustools.jitdynamo.plugin.DynamoPluginResourceLimits
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * [DynamoPluginBackendAdapter] backed by [WebDynamoEngine] on WasmJS targets.
 */
class WebPluginBackendAdapter(
    private val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
) : DynamoPluginBackendAdapter {
    override val backendName: String = "web-wasmjs"

    override val supportsAsyncInvocation: Boolean = true

    override fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule {
        val engine = WebDynamoEngine(
            allowInterpreterFallback = true,
            hooks = hooks
        )
        return engine.compile(module)
    }
}
