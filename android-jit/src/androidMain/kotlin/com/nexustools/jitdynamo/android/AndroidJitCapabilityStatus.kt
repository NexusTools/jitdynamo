package com.nexustools.jitdynamo.android

import com.nexustools.jitdynamo.native.NativeArchitecture

/**
 * Runtime capability probe result describing whether per-ABI native W^X JIT execution
 * is usable on the current Android host or why execution must fall back to Tier 0.
 */
data class AndroidJitCapabilityStatus(
    val state: State,
    val abiName: String,
    val architecture: NativeArchitecture?,
    val pageSizeBytes: Int,
    val detail: String
) {
    enum class State {
        AVAILABLE,
        UNAVAILABLE_UNSUPPORTED_ABI,
        UNAVAILABLE_WX_EXECMEM_DENIED,
        UNAVAILABLE_JNI_NOT_LOADED
    }

    val isJitAvailable: Boolean
        get() = state == State.AVAILABLE
}
