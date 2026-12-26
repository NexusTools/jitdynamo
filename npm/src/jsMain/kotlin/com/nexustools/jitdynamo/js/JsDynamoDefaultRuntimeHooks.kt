@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade over [DynamoDefaultRuntimeHooks].
 */
@JsExport
class JsDynamoDefaultRuntimeHooks {
    internal val core: DynamoDefaultRuntimeHooks = DynamoDefaultRuntimeHooks()
}
