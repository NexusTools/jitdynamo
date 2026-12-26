@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported mirror of [DynamoOptimizationLevel].
 */
@JsExport
enum class JsDynamoOptimizationLevel {
    O0,
    O1,
    O2,
    O3;

    internal fun toCore(): DynamoOptimizationLevel = when (this) {
        O0 -> DynamoOptimizationLevel.O0
        O1 -> DynamoOptimizationLevel.O1
        O2 -> DynamoOptimizationLevel.O2
        O3 -> DynamoOptimizationLevel.O3
    }
}
