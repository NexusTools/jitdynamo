@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported facade over [DynamoIrVerifier].
 */
@JsExport
class JsDynamoIrVerifier {
    private val verifier = DynamoIrVerifier()

    fun verify(module: JsDynamoModule) {
        verifier.verifyModule(module.core)
    }
}
