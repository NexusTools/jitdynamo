@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.aot.js.JsEmitterOptions
import com.nexustools.jitdynamo.aot.js.JsModuleFormat
import com.nexustools.jitdynamo.js.JsDynamoEngine
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade over `:aot-js` [JsDynamoEngine] executing emitted JavaScript modules.
 */
@JsExport
class JsJsDynamoEngine(
    val level: JsDynamoOptimizationLevel = JsDynamoOptimizationLevel.O3
) {
    private val coreStats = DynamoExecutionStats()
    private val engines = ArrayList<JsDynamoEngine>()

    val stats: JsDynamoExecutionStats = JsDynamoExecutionStats(coreStats)

    fun compile(module: JsDynamoModule, hooks: JsDynamoDefaultRuntimeHooks): JsDynamoCompiledModule {
        val engine = JsDynamoEngine(
            options = JsEmitterOptions(
                moduleFormat = JsModuleFormat.FUNCTION_FACTORY,
                optimizationLevel = level.toCore()
            ),
            hooks = hooks.core,
            stats = coreStats
        )
        engines.add(engine)
        return JsDynamoCompiledModule(engine.compile(module.core))
    }

    fun evictModule(key: String) {
        for (engine in engines) {
            engine.evictModule(key)
        }
    }

    fun close() {
        for (engine in engines) {
            engine.close()
        }
        engines.clear()
    }
}
