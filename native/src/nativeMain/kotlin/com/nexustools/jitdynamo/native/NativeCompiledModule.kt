package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import kotlinx.cinterop.Arena
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Compiled module handle managing tiered / Native JIT [NativeCompiledFunction]s,
 * direct native-to-native call tables, class hierarchy tables, and deterministic resource teardown.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
class NativeCompiledModule internal constructor(
    override val declaration: DynamoModule,
    val moduleKey: String,
    val generation: Long,
    private val compiledFunctionsById: MutableMap<String, NativeCompiledFunction>,
    private val compiledFunctionsByName: MutableMap<String, NativeCompiledFunction>,
    private val topLevelInitFn: NativeCompiledFunction?,
    private val allOwnedFunctions: MutableList<NativeCompiledFunction>,
    private val defaultTier: DynamoExecutionTier,
    private val directCallTableArena: Arena,
    private val classHierarchyTable: NativeClassHierarchyTable,
    private val functionLookup: MutableMap<String, DynamoCompiledFunction>,
    private val onCloseCallback: ((NativeCompiledModule) -> Unit)? = null
) : DynamoCompiledModule, AutoCloseable {

    private val closedFlag = AtomicInt(0)
    private val inFlightCalls = AtomicInt(0)

    val isClosed: Boolean
        get() = closedFlag.load() != 0

    override val tier: DynamoExecutionTier
        get() = if (allOwnedFunctions.any { it.tier == DynamoExecutionTier.NATIVE_JIT }) {
            DynamoExecutionTier.NATIVE_JIT
        } else {
            defaultTier
        }

    override val functions: Map<String, DynamoCompiledFunction>
        get() = compiledFunctionsById

    override fun getFunction(idOrName: String): DynamoCompiledFunction? =
        compiledFunctionsById[idOrName] ?: compiledFunctionsByName[idOrName]

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        check(closedFlag.load() == 0) { "NativeCompiledModule '${declaration.name}' has been closed" }
        inFlightCalls.fetchAndAdd(1)
        if (closedFlag.load() != 0) {
            inFlightCalls.fetchAndAdd(-1)
            throw IllegalStateException("NativeCompiledModule '${declaration.name}' has been closed")
        }
        return try {
            val fn = getFunction(idOrName)
                ?: throw IllegalArgumentException("Function '$idOrName' not found in module '${declaration.name}'")
            fn.invoke(args, receiver)
        } finally {
            inFlightCalls.fetchAndAdd(-1)
        }
    }

    override fun executeTopLevelInit(): Any? {
        check(closedFlag.load() == 0) { "NativeCompiledModule '${declaration.name}' has been closed" }
        inFlightCalls.fetchAndAdd(1)
        if (closedFlag.load() != 0) {
            inFlightCalls.fetchAndAdd(-1)
            throw IllegalStateException("NativeCompiledModule '${declaration.name}' has been closed")
        }
        return try {
            topLevelInitFn?.invoke(emptyArray(), null) ?: Unit
        } finally {
            inFlightCalls.fetchAndAdd(-1)
        }
    }

    internal fun ownedFunctionsSnapshot(): List<NativeCompiledFunction> =
        allOwnedFunctions.toList()

    override fun close() {
        if (!closedFlag.compareAndSet(0, 1)) return
        while (inFlightCalls.load() > 0) {
            yieldNativeThread()
        }
        for (fn in allOwnedFunctions) {
            fn.close()
        }
        allOwnedFunctions.clear()
        compiledFunctionsById.clear()
        compiledFunctionsByName.clear()
        functionLookup.clear()
        classHierarchyTable.clear()
        directCallTableArena.clear()
        onCloseCallback?.invoke(this)
    }
}
