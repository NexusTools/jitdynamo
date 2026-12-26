package com.nexustools.jitdynamo.js

/**
 * Probes real WebAssembly support by validating and instantiating the minimal
 * 8-byte WebAssembly module (`00 61 73 6d 01 00 00 00`).
 */
object WebWasmCapabilityProbe {
    internal val MINIMAL_WASM_MODULE: ByteArray = byteArrayOf(
        0x00, 0x61, 0x73, 0x6d,
        0x01, 0x00, 0x00, 0x00
    )

    fun probe(): WebWasmCapabilityStatus = JsPlatformBridge.probeWasmCapability(MINIMAL_WASM_MODULE)
}
