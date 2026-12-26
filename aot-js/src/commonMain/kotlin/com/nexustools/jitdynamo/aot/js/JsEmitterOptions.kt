package com.nexustools.jitdynamo.aot.js

import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry

/**
 * Configuration options controlling JavaScript source emission from [com.nexustools.jitdynamo.ir.DynamoModule].
 */
data class JsEmitterOptions(
    val moduleFormat: JsModuleFormat = JsModuleFormat.ESM,
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val strictMode: Boolean = true,
    val enableFuelWatchdog: Boolean = false,
    val emitSourceComments: Boolean = false
)
