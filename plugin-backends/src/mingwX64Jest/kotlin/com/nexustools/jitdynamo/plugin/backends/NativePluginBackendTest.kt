package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.plugin.DynamoPluginEngine
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val nativePluginBackendSuite = jestSuite("NativePluginBackendAdapter") {
    test("PlatformPluginBackendFactory returns NativePluginBackendAdapter with allowInterpreterFallback=false") {
        val adapter = PlatformPluginBackendFactory.createDefault()
        expect(adapter is NativePluginBackendAdapter).toBe(true)
        val native = adapter as NativePluginBackendAdapter
        expect(native.backendName).toBe("native-jit")
        expect(native.policy.forceTier).toBe(DynamoExecutionTier.NATIVE_JIT)
        expect(native.policy.allowInterpreterFallback).toBe(false)
    }

    test("DynamoPluginEngine constructs with NativePluginBackendAdapter") {
        val engine = DynamoPluginEngine(backendAdapter = NativePluginBackendAdapter())
        expect(engine.backendAdapter.backendName).toBe("native-jit")
    }
}
