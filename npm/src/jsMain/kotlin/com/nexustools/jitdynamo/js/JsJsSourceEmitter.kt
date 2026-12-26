@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.aot.js.JsEmitterOptions
import com.nexustools.jitdynamo.aot.js.JsSourceEmitter
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade over `:aot-js` [JsSourceEmitter].
 */
@JsExport
class JsJsSourceEmitter(
    val level: JsDynamoOptimizationLevel = JsDynamoOptimizationLevel.O3
) {
    private val emitter = JsSourceEmitter(
        options = JsEmitterOptions(optimizationLevel = level.toCore())
    )

    fun emit(module: JsDynamoModule): String = emitter.emit(module.core)
}
