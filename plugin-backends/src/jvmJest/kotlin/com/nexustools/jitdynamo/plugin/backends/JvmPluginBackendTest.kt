package com.nexustools.jitdynamo.plugin.backends

import com.nexustools.jitdynamo.plugin.DynamoPluginEngine
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val jvmPluginBackendSuite = jestSuite("JvmPluginBackendAdapter") {
    test("PlatformPluginBackendFactory returns JvmPluginBackendAdapter with allowInterpreterFallback=false") {
        val adapter = PlatformPluginBackendFactory.createDefault()
        expect(adapter is JvmPluginBackendAdapter).toBe(true)
        val jvm = adapter as JvmPluginBackendAdapter
        expect(jvm.backendName).toBe("jvm-bytecode")
        expect(jvm.policy.forceTier).toBe(DynamoExecutionTier.JVM_BYTECODE)
        expect(jvm.policy.allowInterpreterFallback).toBe(false)
    }

    test("DynamoPluginEngine constructs with JvmPluginBackendAdapter") {
        val engine = DynamoPluginEngine(backendAdapter = JvmPluginBackendAdapter())
        expect(engine.backendAdapter.backendName).toBe("jvm-bytecode")
    }
}
