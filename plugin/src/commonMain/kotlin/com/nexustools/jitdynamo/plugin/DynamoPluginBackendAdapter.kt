package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * Backend adapter SPI used by [DynamoPluginEngine] to compile verified plugin modules for execution.
 */
interface DynamoPluginBackendAdapter {
    val backendName: String

    val supportsAsyncInvocation: Boolean
        get() = false

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule

    suspend fun compileModuleAsync(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule = compileModule(module, hooks, limits)
}
