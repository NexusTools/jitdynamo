package com.nexustools.jitdynamo.js

/**
 * Result of probing whether the current JS/Wasm host environment supports
 * runtime WebAssembly validation and instantiation.
 */
enum class WebWasmCapabilityStatus {
    AVAILABLE,
    UNAVAILABLE_NO_WEBASSEMBLY_API,
    UNAVAILABLE_CSP_BLOCKED,
    UNAVAILABLE_INSTANTIATION_FAILED
}
