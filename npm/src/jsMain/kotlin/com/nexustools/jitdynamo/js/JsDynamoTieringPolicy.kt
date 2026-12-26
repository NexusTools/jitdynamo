@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported configuration facade for [DynamoTieringPolicy].
 */
@JsExport
class JsDynamoTieringPolicy(
    val invocationThreshold: Int = 32,
    val loopBackEdgeThreshold: Int = 512,
    val allowInterpreterFallback: Boolean = true,
    val forceTier: JsDynamoExecutionTier? = null
) {
    internal fun toCore(): DynamoTieringPolicy = DynamoTieringPolicy(
        invocationThreshold = invocationThreshold,
        loopBackEdgeThreshold = loopBackEdgeThreshold,
        allowInterpreterFallback = allowInterpreterFallback,
        forceTier = forceTier?.toCore()
    )
}
