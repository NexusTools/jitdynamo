package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.aot.js.JsEmitterOptions
import com.nexustools.jitdynamo.aot.js.JsModuleFormat
import com.nexustools.jitdynamo.aot.js.JsSourceEmitter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * In-process JavaScript JIT engine for JS and WasmJs hosts.
 * Compiles [DynamoModule]s to strict-mode JS factories at `O3` by default.
 */
class JsDynamoEngine(
    val options: JsEmitterOptions = JsEmitterOptions(
        moduleFormat = JsModuleFormat.FUNCTION_FACTORY,
        optimizationLevel = DynamoOptimizationLevel.O3
    ),
    val hooks: DynamoRuntimeHooks = DynamoDefaultRuntimeHooks.INSTANCE,
    val stats: DynamoExecutionStats = DynamoExecutionStats()
) : AutoCloseable {
    private val emitter = JsSourceEmitter(
        options.copy(moduleFormat = JsModuleFormat.FUNCTION_FACTORY)
    )
    private val modules = LinkedHashMap<String, JsCompiledModule>()
    private var closed: Boolean = false

    fun compile(module: DynamoModule): JsCompiledModule {
        checkNotDisposed()
        modules[module.name]?.let { return it }
        val jsSource = emitter.emit(module)
        val exportsObj = JsPlatformBridge.compileFactory(jsSource, hooks)
        val compiled = JsCompiledModule(module, jsSource, exportsObj, stats)
        modules[module.name] = compiled
        return compiled
    }

    fun evictModule(name: String): Boolean {
        val removed = modules.remove(name) ?: return false
        removed.close()
        return true
    }

    fun invalidateFile(filePath: String): Int {
        val toRemove = modules.entries
            .filter { (_, mod) -> mod.module.sourceFile == filePath }
            .map { it.key }
        for (key in toRemove) {
            evictModule(key)
        }
        return toRemove.size
    }

    override fun close() {
        if (!closed) {
            closed = true
            val snapshot = modules.values.toList()
            modules.clear()
            for (mod in snapshot) {
                mod.close()
            }
        }
    }

    private fun checkNotDisposed() {
        if (closed) {
            throw IllegalStateException("JsDynamoEngine has been closed")
        }
    }
}
