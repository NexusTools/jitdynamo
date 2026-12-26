package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.plugin.DynamoPluginEngine
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val androidPluginBackendSuite = jestSuite("AndroidPluginBackendAdapter") {
    test("PlatformPluginBackendFactory returns AndroidPluginBackendAdapter with allowInterpreterFallback=false") {
        val adapter = PlatformPluginBackendFactory.createDefault()
        expect(adapter is AndroidPluginBackendAdapter).toBe(true)
        val android = adapter as AndroidPluginBackendAdapter
        expect(android.backendName).toBe("android-native-jit")
        expect(android.policy.forceTier).toBe(DynamoExecutionTier.NATIVE_JIT)
        expect(android.policy.allowInterpreterFallback).toBe(false)
    }

    test("DynamoPluginEngine constructs with AndroidPluginBackendAdapter") {
        val engine = DynamoPluginEngine(backendAdapter = AndroidPluginBackendAdapter())
        expect(engine.backendAdapter.backendName).toBe("android-native-jit")
    }
}
