@file:OptIn(ExperimentalJsExport::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/**
 * JS-exported mirror of [DynamoExecutionTier].
 */
@JsExport
enum class JsDynamoExecutionTier {
    INTERPRETER,
    JVM_BYTECODE,
    JVM_JAVAC,
    NATIVE_JIT,
    WASM_JIT,
    JS_JIT;

    internal fun toCore(): DynamoExecutionTier = when (this) {
        INTERPRETER -> DynamoExecutionTier.INTERPRETER
        JVM_BYTECODE -> DynamoExecutionTier.JVM_BYTECODE
        JVM_JAVAC -> DynamoExecutionTier.JVM_JAVAC
        NATIVE_JIT -> DynamoExecutionTier.NATIVE_JIT
        WASM_JIT -> DynamoExecutionTier.WASM_JIT
        JS_JIT -> DynamoExecutionTier.JS_JIT
    }

    internal companion object {
        fun fromCore(tier: DynamoExecutionTier): JsDynamoExecutionTier = when (tier) {
            DynamoExecutionTier.INTERPRETER -> INTERPRETER
            DynamoExecutionTier.JVM_BYTECODE -> JVM_BYTECODE
            DynamoExecutionTier.JVM_JAVAC -> JVM_JAVAC
            DynamoExecutionTier.NATIVE_JIT -> NATIVE_JIT
            DynamoExecutionTier.WASM_JIT -> WASM_JIT
            DynamoExecutionTier.JS_JIT -> JS_JIT
        }
    }
}
