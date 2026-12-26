@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported read-only facade over [DynamoExecutionStats].
 */
@JsExport
class JsDynamoExecutionStats internal constructor(
    internal val core: DynamoExecutionStats
) {
    val interpreterInvocations: Double get() = core.interpreterInvocations.toDouble()
    val jvmInvocations: Double get() = core.jvmInvocations.toDouble()
    val nativeInvocations: Double get() = core.nativeInvocations.toDouble()
    val wasmInvocations: Double get() = core.wasmInvocations.toDouble()
    val jsInvocations: Double get() = core.jsInvocations.toDouble()
    val loopBackEdges: Double get() = core.loopBackEdges.toDouble()
    val tierPromotions: Double get() = core.tierPromotions.toDouble()
    val icHits: Double get() = core.icHits.toDouble()
    val icMisses: Double get() = core.icMisses.toDouble()
    val exceptionsThrown: Double get() = core.exceptionsThrown.toDouble()
    val promotionFailures: Double get() = core.promotionFailures.toDouble()
    fun totalInvocations(): Double = core.totalInvocations().toDouble()
}
