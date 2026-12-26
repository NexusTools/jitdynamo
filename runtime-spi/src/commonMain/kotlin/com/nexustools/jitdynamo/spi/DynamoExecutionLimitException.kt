package com.nexustools.jitdynamo.spi

import kotlin.jvm.JvmOverloads

/**
 * Exception thrown when guest execution exceeds a configured runtime resource or step budget.
 */
class DynamoExecutionLimitException @JvmOverloads constructor(
    val limitKind: String,
    message: String = "Execution limit exceeded: $limitKind",
    cause: Throwable? = null,
    stackTraceLines: List<DynamoStackTraceLine> = emptyList()
) : DynamoException(limitKind, message, cause, stackTraceLines) {
    override fun withStackTrace(lines: List<DynamoStackTraceLine>): DynamoExecutionLimitException =
        if (stackTraceLines.isNotEmpty() || lines.isEmpty()) {
            this
        } else {
            DynamoExecutionLimitException(
                limitKind = limitKind,
                message = message ?: "Execution limit exceeded: $limitKind",
                cause = cause,
                stackTraceLines = lines
            )
        }
}
