@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade over [DynamoOptimizationPipeline] defaulting to `O3`.
 */
@JsExport
class JsDynamoOptimizationPipeline(
    val level: JsDynamoOptimizationLevel = JsDynamoOptimizationLevel.O3
) {
    private val pipeline = DynamoOptimizationPipeline(level.toCore())

    fun optimize(module: JsDynamoModule): JsDynamoModule =
        JsDynamoModule(pipeline.optimizeModule(module.core))
}
