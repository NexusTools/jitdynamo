package com.nexustools.jitdynamo.spi

import kotlin.jvm.JvmOverloads

/**
 * Exception thrown when a guest capability or host syscall target is denied by the active host policy.
 */
class DynamoCapabilityDeniedException @JvmOverloads constructor(
    val capabilityTarget: String,
    message: String = "Capability denied: $capabilityTarget",
    cause: Throwable? = null,
    stackTraceLines: List<DynamoStackTraceLine> = emptyList()
) : DynamoException(capabilityTarget, message, cause, stackTraceLines) {
    override fun withStackTrace(lines: List<DynamoStackTraceLine>): DynamoCapabilityDeniedException =
        if (stackTraceLines.isNotEmpty() || lines.isEmpty()) {
            this
        } else {
            DynamoCapabilityDeniedException(
                capabilityTarget = capabilityTarget,
                message = message ?: "Capability denied: $capabilityTarget",
                cause = cause,
                stackTraceLines = lines
            )
        }
}
