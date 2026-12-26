package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.wasm.WasmDynamoEngine

/**
 * Unified Web execution engine that automatically selects [WasmDynamoEngine] when WebAssembly
 * is available and the module is synchronous Wasm-compatible, automatically compiles & executes
 * via [JsDynamoEngine] when Wasm is unavailable/blocked/forced off or the module contains
 * `isAsync = true` functions, and falls back to [DynamoInterpreter] only if JS codegen is also
 * blocked and `allowInterpreterFallback == true`.
 */
class WebDynamoEngine(
    private val allowInterpreterFallback: Boolean = false,
    private val hooks: DynamoRuntimeHooks = DynamoDefaultRuntimeHooks.INSTANCE,
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    private val forceWasmUnavailable: Boolean = false
) : AutoCloseable {
    private val wasmEngine = WasmDynamoEngine()
    private val jsEngine = JsDynamoEngine(hooks = hooks, stats = stats)
    private var closed: Boolean = false

    val wasmCapability: WebWasmCapabilityStatus by lazy {
        if (forceWasmUnavailable) {
            WebWasmCapabilityStatus.UNAVAILABLE_INSTANTIATION_FAILED
        } else {
            WebWasmCapabilityProbe.probe()
        }
    }

    fun compile(module: DynamoModule): DynamoCompiledModule {
        checkNotDisposed()
        val hasAsyncFunctions = module.functions.any { it.isAsync }
        val useWasm = !forceWasmUnavailable &&
            !hasAsyncFunctions &&
            wasmCapability == WebWasmCapabilityStatus.AVAILABLE

        if (useWasm) {
            return try {
                wasmEngine.compileModule(module, hooks)
            } catch (_: Throwable) {
                compileJsOrInterpreter(module)
            }
        }
        return compileJsOrInterpreter(module)
    }

    private fun compileJsOrInterpreter(module: DynamoModule): DynamoCompiledModule {
        return try {
            jsEngine.compile(module)
        } catch (jsErr: Throwable) {
            if (allowInterpreterFallback) {
                DynamoInterpreter(hooks = hooks, stats = stats).compileModule(module)
            } else {
                throw jsErr
            }
        }
    }

    fun evictModule(name: String): Boolean {
        val jsEvicted = jsEngine.evictModule(name)
        val wasmEvicted = wasmEngine.evictModule(name)
        return jsEvicted || wasmEvicted
    }

    fun invalidateFile(filePath: String): Int {
        return jsEngine.invalidateFile(filePath) + wasmEngine.invalidateFile(filePath)
    }

    override fun close() {
        if (!closed) {
            closed = true
            jsEngine.close()
            wasmEngine.close()
        }
    }

    private fun checkNotDisposed() {
        if (closed) {
            throw IllegalStateException("WebDynamoEngine has been closed")
        }
    }
}
