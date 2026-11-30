package com.nexustools.jitdynamo.wrapper

/**
 * Code generation mode for 1:1 Kotlin and Java class wrappers.
 */
enum class DynamoWrapperMode {
    /**
     * Generates 1:1 typed classes backed by a [DynamoClassController] delegating into
     * live JVM bytecode, Desktop Native JIT, or Interpreter tiers with hot-reload support.
     */
    COMPILED_BACKED,

    /**
     * Generates pure self-contained Kotlin/Java classes with no controller dependency.
     */
    STANDALONE_AOT
}
