package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoNumericKernel

/**
 * Instantiated WebAssembly [DynamoCompiledModule] owning its [WasmLinearMemory],
 * [WasmModuleArtifact], execution context, and lifecycle cleanup via [close].
 */
class WasmCompiledModule internal constructor(
    override val declaration: DynamoModule,
    val moduleKey: String,
    val artifact: WasmModuleArtifact,
    val linearMemory: WasmLinearMemory,
    val stats: DynamoExecutionStats,
    internal val context: WasmExecutionContext,
    instanceHandle: WasmInstanceHandle,
    private val onCloseCallback: ((WasmCompiledModule) -> Unit)? = null
) : DynamoCompiledModule, AutoCloseable {
    internal var instanceHandle: WasmInstanceHandle? = instanceHandle
    private val mutableFunctionsById = LinkedHashMap<String, WasmCompiledFunction>()
    private val mutableFunctionsByName = LinkedHashMap<String, WasmCompiledFunction>()
    private var topLevelInitFn: WasmCompiledFunction? = null

    var isClosed: Boolean = false
        private set

    override val tier: DynamoExecutionTier = DynamoExecutionTier.WASM_JIT

    override val functions: Map<String, DynamoCompiledFunction>
        get() = LinkedHashMap(mutableFunctionsById)

    init {
        context.compiledModule = this
        context.instanceHandle = instanceHandle
        for (meta in artifact.functions) {
            val fn = WasmCompiledFunction(meta, this, context)
            mutableFunctionsById[meta.id] = fn
            if (meta.name !in mutableFunctionsByName) {
                mutableFunctionsByName[meta.name] = fn
            }
        }
        val initId = declaration.topLevelInit?.id
        topLevelInitFn = initId?.let { mutableFunctionsById[it] }
    }

    override fun getFunction(idOrName: String): DynamoCompiledFunction? {
        if (isClosed) return null
        return mutableFunctionsById[idOrName] ?: mutableFunctionsByName[idOrName]
    }

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        if (isClosed) {
            throw DynamoException(this, "WasmCompiledModule '${declaration.name}' has been closed")
        }
        val fn = getFunction(idOrName)
            ?: throw NoSuchElementException("Function '$idOrName' not found in WASM module '${declaration.name}'")
        return fn.invoke(args, receiver)
    }

    override fun executeTopLevelInit(): Any? {
        if (isClosed) {
            throw DynamoException(this, "WasmCompiledModule '${declaration.name}' has been closed")
        }
        return topLevelInitFn?.invoke(emptyArray(), null) ?: Unit
    }

    override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? {
        if (isClosed) return null
        val fn = mutableFunctionsById[idOrName] ?: mutableFunctionsByName[idOrName] ?: return null
        return WasmNumericKernel(fn)
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        val inst = instanceHandle
        instanceHandle = null
        mutableFunctionsById.clear()
        mutableFunctionsByName.clear()
        topLevelInitFn = null
        if (inst != null) {
            WasmPlatformBridge.disposeInstance(inst)
        }
        WasmContextRegistry.unregister(context.ctxId)
        context.clear()
        linearMemory.close()
        onCloseCallback?.invoke(this)
    }
}
