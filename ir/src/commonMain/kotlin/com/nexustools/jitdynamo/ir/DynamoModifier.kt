package com.nexustools.jitdynamo.ir

/**
 * Semantic modifiers preserved across IR, JVM bytecode, Native JIT, and AOT class wrappers.
 */
enum class DynamoModifier {
    ABSTRACT,
    FINAL,
    STATIC,
    READONLY,
    OPEN,
    OVERRIDE,
    INTERFACE,
    ENUM,
    SEALED,
    ASYNC,
    GENERATOR,
    EXTERN
}
