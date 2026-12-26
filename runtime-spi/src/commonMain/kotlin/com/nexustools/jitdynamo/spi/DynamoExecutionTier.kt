package com.nexustools.jitdynamo.spi

/**
 * Execution tier available for compiling or interpreting a [com.nexustools.jitdynamo.ir.DynamoModule].
 */
enum class DynamoExecutionTier {
    INTERPRETER,
    JVM_BYTECODE,
    JVM_JAVAC,
    NATIVE_JIT,
    WASM_JIT,
    JS_JIT
}
