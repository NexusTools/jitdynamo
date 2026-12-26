package com.nexustools.jitdynamo.wasm

/**
 * Capability probe result describing whether a WebKit/`WKWebView` WebContent host can compile
 * and execute WebAssembly modules (or is restricted by Apple Lockdown Mode or process failure).
 */
data class WkWebViewWasmAvailability(
    val status: Status,
    val supportsSimd: Boolean = false,
    val supportsWorker: Boolean = false,
    val detail: String = ""
) {
    enum class Status {
        AVAILABLE,
        UNAVAILABLE_LOCKDOWN_MODE,
        UNAVAILABLE_WEBCONTENT_FAILED
    }

    val isAvailable: Boolean
        get() = status == Status.AVAILABLE
}
