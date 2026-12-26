package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * Internal JS/Wasm host bridge for strict-mode `new Function("__dynamoRuntime", body)`
 * compilation, invocation, async promise awaiting, and Wasm capability probing.
 */
internal expect object JsPlatformBridge {
    fun probeWasmCapability(minimalModuleBytes: ByteArray): WebWasmCapabilityStatus

    fun compileFactory(factoryBody: String, hooks: DynamoRuntimeHooks): Any?

    fun invokeFunction(exportsObj: Any?, name: String, args: Array<out Any?>): Any?

    suspend fun invokeAsyncFunction(exportsObj: Any?, name: String, args: Array<out Any?>): Any?

    fun disposeExports(exportsObj: Any?)
}
