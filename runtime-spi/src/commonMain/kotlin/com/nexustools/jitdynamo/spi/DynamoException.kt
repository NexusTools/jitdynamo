package com.nexustools.jitdynamo.spi

import kotlin.jvm.JvmOverloads

/**
 * Host exception wrapper carrying a guest runtime exception payload across JVM/Native/Interpreter boundaries.
 */
open class DynamoException @JvmOverloads constructor(
    val payload: Any?,
    message: String = payload?.toString() ?: "Dynamo runtime exception",
    cause: Throwable? = payload as? Throwable,
    val stackTraceLines: List<DynamoStackTraceLine> = emptyList()
) : RuntimeException(message, cause) {
    open fun withStackTrace(lines: List<DynamoStackTraceLine>): DynamoException =
        if (stackTraceLines.isNotEmpty() || lines.isEmpty()) {
            this
        } else {
            DynamoException(
                payload = payload,
                message = message ?: "Dynamo runtime exception",
                cause = cause,
                stackTraceLines = lines
            )
        }
}
