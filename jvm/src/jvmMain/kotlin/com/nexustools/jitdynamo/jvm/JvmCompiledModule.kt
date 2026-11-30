package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier

/**
 * Compiled JVM bytecode handle for a [DynamoModule], retaining its emitted `.class` bytes,
 * isolated [DynamoClassLoader], loaded [Class] instances, and cache-hit status, and releasing
 * all strong class/method/context references upon [close].
 */
class JvmCompiledModule(
    override val declaration: DynamoModule,
    override val tier: DynamoExecutionTier,
    functions: Map<String, DynamoCompiledFunction>,
    val classBytes: Map<String, ByteArray>,
    val classLoader: DynamoClassLoader,
    loadedClasses: Map<String, Class<*>>,
    val cacheHit: Boolean,
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    functionsByName: Map<String, DynamoCompiledFunction> = emptyMap(),
    topLevelInitFn: DynamoCompiledFunction? = null,
    private val moduleContext: JvmHooksContext.ModuleContext? = null,
    val cacheKey: String? = null
) : DynamoCompiledModule, AutoCloseable {
    private val mutableFunctions = LinkedHashMap(functions)
    private val mutableLoadedClasses = LinkedHashMap(loadedClasses)
    private val mutableFunctionsByName = LinkedHashMap(functionsByName)
    private var mutableTopLevelInitFn: DynamoCompiledFunction? = topLevelInitFn

    @Volatile
    var isClosed: Boolean = false
        private set

    override val functions: Map<String, DynamoCompiledFunction>
        get() = mutableFunctions

    val loadedClasses: Map<String, Class<*>>
        get() = mutableLoadedClasses

    override fun getFunction(idOrName: String): DynamoCompiledFunction? =
        mutableFunctions[idOrName] ?: mutableFunctionsByName[idOrName]

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        check(!isClosed) { "JvmCompiledModule '${declaration.name}' has been closed" }
        val fn = getFunction(idOrName)
            ?: throw NoSuchElementException("Function '$idOrName' not found in JVM module '${declaration.name}'")
        return fn.invoke(args, receiver)
    }

    override fun executeTopLevelInit(): Any? {
        check(!isClosed) { "JvmCompiledModule '${declaration.name}' has been closed" }
        return mutableTopLevelInitFn?.invoke() ?: Unit
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        mutableFunctions.clear()
        mutableFunctionsByName.clear()
        mutableLoadedClasses.clear()
        mutableTopLevelInitFn = null
        moduleContext?.clear()
        classLoader.close()
    }
}
