@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported handle wrapping a compiled [DynamoCompiledModule].
 */
@JsExport
class JsDynamoCompiledModule internal constructor(
    internal val core: DynamoCompiledModule
) {
    val tier: JsDynamoExecutionTier
        get() = JsDynamoExecutionTier.fromCore(core.tier)

    fun invoke(functionName: String, args: Array<dynamic>): dynamic {
        val result = core.invokeFunction(functionName, args.unsafeCast<Array<Any?>>())
        return if (result is Long) result.toDouble() else result
    }
}
