package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor

/**
 * Pre-allocated mutable frame entry stored inside [DynamoStackTraceSupport].
 */
class DynamoStackFrameEntry(
    var descriptor: DynamoStackFrameDescriptor? = null,
    var fallbackName: String = "",
    var line: Int = -1
) {
    fun set(descriptor: DynamoStackFrameDescriptor?, fallbackName: String, line: Int) {
        this.descriptor = descriptor
        this.fallbackName = fallbackName
        this.line = line
    }

    fun clear() {
        descriptor = null
        fallbackName = ""
        line = -1
    }

    fun toStackTraceLine(): DynamoStackTraceLine {
        val desc = descriptor ?: return DynamoStackTraceLine(
            functionName = fallbackName,
            line = line
        )
        val fnName = desc.originalFunctionName.ifEmpty { fallbackName }
        return DynamoStackTraceLine(
            functionName = fnName,
            className = desc.originalClassName,
            namespace = desc.originalNamespace,
            sourceFile = desc.sourceFile,
            line = line,
            isStatic = desc.isStatic,
            callKind = desc.callKind,
            canonicalId = desc.canonicalId
        )
    }
}
