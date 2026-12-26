package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.native.NativeJitEngine
import com.nexustools.jitdynamo.plugin.DynamoPluginBackendAdapter
import com.nexustools.jitdynamo.plugin.DynamoPluginResourceLimits
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

/**
 * Desktop native JIT backend adapter for [com.nexustools.jitdynamo.plugin.DynamoPluginEngine].
 */
class NativePluginBackendAdapter(
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(
        forceTier = DynamoExecutionTier.NATIVE_JIT,
        allowInterpreterFallback = false
    ),
    val stats: DynamoExecutionStats = DynamoExecutionStats()
) : DynamoPluginBackendAdapter {
    override val backendName: String = "native-jit"

    private val engine = NativeJitEngine(
        policy = policy,
        stats = stats,
        optimizationLevel = optimizationLevel
    )

    override fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule {
        return engine.compileModule(module, hooks)
    }
}
