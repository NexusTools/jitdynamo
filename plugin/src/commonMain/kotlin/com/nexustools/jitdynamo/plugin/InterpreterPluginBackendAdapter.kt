package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoNumericKernel
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * Default portable [DynamoPluginBackendAdapter] backed by the Tier 0 [DynamoInterpreter].
 */
class InterpreterPluginBackendAdapter(
    private val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
) : DynamoPluginBackendAdapter {
    override val backendName: String = "interpreter"

    override fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        limits: DynamoPluginResourceLimits
    ): DynamoCompiledModule {
        val interpreter = DynamoInterpreter(
            hooks = hooks,
            optimizationLevel = optimizationLevel
        )
        val compiled = interpreter.compileModule(module)
        val sandboxedHooks = hooks as? SandboxedPluginRuntimeHooks ?: return compiled
        return ArenaBoundInterpretedModule(compiled, interpreter, sandboxedHooks)
    }

    private class ArenaBoundInterpretedModule(
        private val delegate: DynamoCompiledModule,
        private val interpreter: DynamoInterpreter,
        private val sandboxedHooks: SandboxedPluginRuntimeHooks
    ) : DynamoCompiledModule {
        override val declaration: DynamoModule
            get() = delegate.declaration

        override val tier: DynamoExecutionTier
            get() = delegate.tier

        override val functions: Map<String, DynamoCompiledFunction>
            get() = delegate.functions

        override fun getFunction(idOrName: String): DynamoCompiledFunction? =
            delegate.getFunction(idOrName)

        override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? =
            interpreter.withArena(sandboxedHooks.arena) {
                delegate.invokeFunction(idOrName, args, receiver)
            }

        override fun executeTopLevelInit(): Any? =
            interpreter.withArena(sandboxedHooks.arena) {
                delegate.executeTopLevelInit()
            }

        override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? =
            delegate.resolveNumericKernel(idOrName)

        override fun close() {
            delegate.close()
        }
    }
}
