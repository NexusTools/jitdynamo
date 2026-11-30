package com.nexustools.jitdynamo.ir

/**
 * Member and type visibility levels mapped cleanly to JVM, Kotlin, and Java targets.
 */
enum class DynamoVisibility {
    PUBLIC,
    PROTECTED,
    PRIVATE,
    INTERNAL
}
