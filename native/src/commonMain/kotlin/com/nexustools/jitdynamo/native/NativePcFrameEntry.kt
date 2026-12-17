package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.spi.DynamoStackTraceLine

/**
 * Maps a compiled machine-code byte offset ([pcOffset]) within a [NativeCompiledUnit]
 * to its IR basic block, source line, and [DynamoStackFrameDescriptor] for lazy stack-trace materialization.
 */
internal data class NativePcFrameEntry(
    val pcOffset: Int,
    val blockId: Int,
    val line: Int,
    val descriptor: DynamoStackFrameDescriptor?
) {
    fun toStackTraceLine(fallbackName: String): DynamoStackTraceLine {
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
