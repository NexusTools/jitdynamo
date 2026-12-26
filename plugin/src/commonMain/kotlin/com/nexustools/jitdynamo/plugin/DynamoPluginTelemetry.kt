package com.nexustools.jitdynamo.plugin

/**
 * Mutable execution telemetry counters attached to a loaded plugin generation.
 */
data class DynamoPluginTelemetry(
    val generation: Long,
    val backendName: String,
    var invocations: Long = 0L,
    var syscallCount: Long = 0L,
    var deniedSyscalls: Long = 0L,
    var fuelExhaustions: Long = 0L
)
