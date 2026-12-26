@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported status describing WebAssembly availability in the current host environment.
 */
@JsExport
enum class JsWebWasmCapabilityStatus {
    AVAILABLE,
    UNAVAILABLE_DISABLED,
    UNAVAILABLE_UNSUPPORTED_RUNTIME
}
