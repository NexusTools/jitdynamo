@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * Adaptive JS-exported engine delegating directly to [WebDynamoEngine], which uses
 * WebAssembly JIT when available and enabled, automatically falling back to JS codegen otherwise.
 */
@JsExport
class JsWebDynamoEngine(
    val level: JsDynamoOptimizationLevel = JsDynamoOptimizationLevel.O3,
    val enableWasm: Boolean = true
) {
    private val coreStats = DynamoExecutionStats()
    private val engines = ArrayList<WebDynamoEngine>()

    val stats: JsDynamoExecutionStats = JsDynamoExecutionStats(coreStats)

    fun wasmCapabilityStatus(): JsWebWasmCapabilityStatus = when {
        !enableWasm -> JsWebWasmCapabilityStatus.UNAVAILABLE_DISABLED
        WebWasmCapabilityProbe.probe() == WebWasmCapabilityStatus.AVAILABLE -> JsWebWasmCapabilityStatus.AVAILABLE
        else -> JsWebWasmCapabilityStatus.UNAVAILABLE_UNSUPPORTED_RUNTIME
    }

    fun compile(module: JsDynamoModule, hooks: JsDynamoDefaultRuntimeHooks): JsDynamoCompiledModule {
        val engine = WebDynamoEngine(
            allowInterpreterFallback = false,
            hooks = hooks.core,
            stats = coreStats,
            forceWasmUnavailable = !enableWasm
        )
        engines.add(engine)
        return JsDynamoCompiledModule(engine.compile(module.core))
    }

    fun close() {
        for (engine in engines) {
            engine.close()
        }
        engines.clear()
    }
}
