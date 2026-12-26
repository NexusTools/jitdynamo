package com.nexustools.jitdynamo.bytecode

/**
 * Encoding options controlling debug info stripping and feature flags in `.dynbc` containers.
 */
data class DynamoBytecodeOptions(
    val includeDebugInfo: Boolean = true,
    val featureFlags: Int = 0
)
