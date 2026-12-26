package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.plugin.DynamoPluginBackendAdapter

actual object PlatformPluginBackendFactory {
    actual fun createDefault(
        optimizationLevel: DynamoOptimizationLevel
    ): DynamoPluginBackendAdapter = AndroidPluginBackendAdapter(optimizationLevel = optimizationLevel)
}
