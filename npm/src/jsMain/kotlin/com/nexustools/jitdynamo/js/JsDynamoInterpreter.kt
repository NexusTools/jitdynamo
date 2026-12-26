@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade over the Tier 0 [DynamoInterpreter].
 */
@JsExport
class JsDynamoInterpreter(
    module: JsDynamoModule,
    hooks: JsDynamoDefaultRuntimeHooks,
    level: JsDynamoOptimizationLevel = JsDynamoOptimizationLevel.O3
) {
    private val interpreter = DynamoInterpreter(
        hooks = hooks.core,
        optimizationLevel = level.toCore()
    )
    private val compiled = interpreter.compileModule(module.core)

    val stats: JsDynamoExecutionStats = JsDynamoExecutionStats(interpreter.stats)

    fun invoke(functionName: String, args: Array<dynamic>): dynamic =
        compiled.invokeFunction(functionName, args.unsafeCast<Array<Any?>>())
}
