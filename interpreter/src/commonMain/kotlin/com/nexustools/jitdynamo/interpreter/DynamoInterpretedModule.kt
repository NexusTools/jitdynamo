@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Tier 0 interpreted handle for a [DynamoModule].
 */
class DynamoInterpretedModule internal constructor(
    override val declaration: DynamoModule,
    private val interpreter: DynamoInterpreter,
    val compiledFunctionsById: Map<String, DynamoInterpretedFunction>,
    private val compiledFunctionsByName: Map<String, DynamoInterpretedFunction>,
    private val topLevelInitFn: DynamoInterpretedFunction?
) : DynamoCompiledModule {
    private val closedRef = AtomicBoolean(false)

    override val tier: DynamoExecutionTier = DynamoExecutionTier.INTERPRETER

    override val functions: Map<String, DynamoCompiledFunction>
        get() = compiledFunctionsById

    override fun getFunction(idOrName: String): DynamoCompiledFunction? =
        compiledFunctionsById[idOrName] ?: compiledFunctionsByName[idOrName]

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        val fn = getFunction(idOrName)
            ?: throw IllegalArgumentException("Function '$idOrName' not found in module '${declaration.name}'")
        return fn.invoke(args, receiver)
    }

    override fun executeTopLevelInit(): Any? =
        topLevelInitFn?.invoke(emptyArray(), null) ?: Unit

    override fun close() {
        if (!closedRef.compareAndSet(false, true)) return
        interpreter.untrackModule(this)
        for (fn in compiledFunctionsById.values) {
            fn.clearCaches()
        }
    }
}
