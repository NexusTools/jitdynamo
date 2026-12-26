@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel
import com.nexustools.jitdynamo.spi.DynamoValueCodec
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

    override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? {
        val fn = compiledFunctionsById[idOrName] ?: compiledFunctionsByName[idOrName] ?: return null
        val params = fn.declaration.params
        val firstType = params.firstOrNull()?.type
        val passArenaParam = firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
        return object : DynamoNumericKernel {
            override val name: String = fn.declaration.name

            override fun invokeArena(arena: DynamoLinearArena, iArg0: Int, iArg1: Int, fArg0: Double): Int {
                if (closedRef.load()) {
                    throw IllegalStateException("Module '${declaration.name}' has been closed")
                }
                val callArgs: Array<Any?> = if (passArenaParam) {
                    arrayOf(arena, iArg0, iArg1, fArg0)
                } else {
                    arrayOf(iArg0, iArg1, fArg0)
                }
                val raw = interpreter.withArena(arena) {
                    fn.invoke(callArgs, null)
                }
                return when (raw) {
                    null, Unit -> 0
                    is Int -> raw
                    is Number -> raw.toInt()
                    is Boolean -> if (raw) 1 else 0
                    else -> DynamoValueCodec.toInt(raw)
                }
            }
        }
    }

    override fun close() {
        if (!closedRef.compareAndSet(false, true)) return
        interpreter.untrackModule(this)
        for (fn in compiledFunctionsById.values) {
            fn.clearCaches()
        }
    }
}
