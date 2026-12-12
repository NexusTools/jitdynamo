package com.nexustools.jitdynamo.jvm

/**
 * Thrown when an emitted JVM method's bytecode reaches or exceeds the JVMS §4.7.3 64KB (`65535`-byte) limit.
 */
class JvmMethodCodeTooLargeException(message: String) : IllegalStateException(message)
