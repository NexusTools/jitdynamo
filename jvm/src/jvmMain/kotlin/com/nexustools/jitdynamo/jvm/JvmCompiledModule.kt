package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import java.lang.invoke.MethodHandle

/**
 * Compiled JVM bytecode handle for a [DynamoModule], retaining its emitted `.class` bytes,
 * isolated [DynamoClassLoader], loaded [Class] instances, and cache-hit status, and releasing
 * all strong class/method/context/byte references upon [close].
 */
class JvmCompiledModule(
    override val declaration: DynamoModule,
    override val tier: DynamoExecutionTier,
    functions: Map<String, DynamoCompiledFunction>,
    classBytes: Map<String, ByteArray>,
    val classLoader: DynamoClassLoader,
    loadedClasses: Map<String, Class<*>>,
    val cacheHit: Boolean,
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    functionsByName: Map<String, DynamoCompiledFunction> = emptyMap(),
    topLevelInitFn: DynamoCompiledFunction? = null,
    private val moduleContext: JvmHooksContext.ModuleContext? = null,
    val cacheKey: String? = null
) : DynamoCompiledModule, AutoCloseable {
    private val lifecycleLock = Any()
    private val mutableFunctions = LinkedHashMap(functions)
    private val mutableClassBytes = LinkedHashMap(classBytes)
    private val mutableLoadedClasses = LinkedHashMap(loadedClasses)
    private val mutableFunctionsByName = LinkedHashMap(functionsByName)
    private var mutableTopLevelInitFn: DynamoCompiledFunction? = topLevelInitFn

    @Volatile
    var isClosed: Boolean = false
        private set

    override val functions: Map<String, DynamoCompiledFunction>
        get() = synchronized(lifecycleLock) { LinkedHashMap(mutableFunctions) }

    val classBytes: Map<String, ByteArray>
        get() = synchronized(lifecycleLock) { LinkedHashMap(mutableClassBytes) }

    val loadedClasses: Map<String, Class<*>>
        get() = synchronized(lifecycleLock) { LinkedHashMap(mutableLoadedClasses) }

    override fun getFunction(idOrName: String): DynamoCompiledFunction? = synchronized(lifecycleLock) {
        if (isClosed) return null
        mutableFunctions[idOrName] ?: mutableFunctionsByName[idOrName]
    }

    fun resolveDirectMethodHandle(functionIdOrName: String): MethodHandle? {
        val fn = getFunction(functionIdOrName) as? JvmCompiledFunction ?: return null
        val ctx = moduleContext ?: return null
        if (ctx.classLoaderOrNull() == null) return null
        return JvmDynamoRuntimeSupport.resolveMethodHandle(fn.binding, ctx)
    }

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        val fn = synchronized(lifecycleLock) {
            if (isClosed) {
                throw DynamoException(this, "JvmCompiledModule '${declaration.name}' has been closed")
            }
            mutableFunctions[idOrName] ?: mutableFunctionsByName[idOrName]
                ?: throw NoSuchElementException("Function '$idOrName' not found in JVM module '${declaration.name}'")
        }
        return fn.invoke(args, receiver)
    }

    override fun executeTopLevelInit(): Any? {
        val initFn = synchronized(lifecycleLock) {
            if (isClosed) {
                throw DynamoException(this, "JvmCompiledModule '${declaration.name}' has been closed")
            }
            mutableTopLevelInitFn
        }
        return initFn?.invoke() ?: Unit
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (isClosed) return
            isClosed = true
            mutableFunctions.clear()
            mutableFunctionsByName.clear()
            mutableClassBytes.clear()
            mutableLoadedClasses.clear()
            mutableTopLevelInitFn = null
        }
        moduleContext?.clear()
        classLoader.close()
    }
}
