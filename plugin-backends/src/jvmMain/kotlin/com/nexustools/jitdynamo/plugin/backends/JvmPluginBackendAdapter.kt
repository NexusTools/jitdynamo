package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.jvm.JvmDynamoEngine
import com.nexustools.jitdynamo.plugin.DynamoPluginBackendAdapter
import com.nexustools.jitdynamo.plugin.DynamoPluginResourceLimits
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

/**
 * JVM bytecode backend adapter for [com.nexustools.jitdynamo.plugin.DynamoPluginEngine].
 */
class JvmPluginBackendAdapter(
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(
        forceTier = DynamoExecutionTier.JVM_BYTECODE,
        allowInterpreterFallback = false
    )
) : DynamoPluginBackendAdapter {
    override val backendName: String = "jvm-bytecode"

    private val engine = JvmDynamoEngine(
        policy = policy,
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
