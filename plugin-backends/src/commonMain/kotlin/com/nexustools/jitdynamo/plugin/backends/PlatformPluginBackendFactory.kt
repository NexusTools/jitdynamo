package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.plugin.DynamoPluginBackendAdapter

/**
 * Selects the default platform-accelerated [DynamoPluginBackendAdapter] for the current target.
 */
expect object PlatformPluginBackendFactory {
    fun createDefault(
        optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
    ): DynamoPluginBackendAdapter
}
