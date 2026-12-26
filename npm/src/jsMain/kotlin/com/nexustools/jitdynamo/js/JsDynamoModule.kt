@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.DynamoModule
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported handle wrapping a compiled or constructed [DynamoModule].
 */
@JsExport
class JsDynamoModule internal constructor(
    internal val core: DynamoModule
) {
    val name: String get() = core.name
    val functionCount: Int get() = core.functions.size
    val functionNames: Array<String> get() = core.functions.map { it.name }.toTypedArray()
}
