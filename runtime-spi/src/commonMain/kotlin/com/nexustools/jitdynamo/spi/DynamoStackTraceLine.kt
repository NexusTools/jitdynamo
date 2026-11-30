package com.nexustools.jitdynamo.spi

/**
 * Materialized stack-frame trace line lazily formatted on exception or backtrace demand.
 */
data class DynamoStackTraceLine(
    val functionName: String,
    val className: String? = null,
    val namespace: String = "",
    val sourceFile: String = "<unknown>",
    val line: Int = -1,
    val isStatic: Boolean = false,
    val callKind: String = "function",
    val canonicalId: String = functionName
) {
    fun format(): String = buildString {
        if (namespace.isNotEmpty()) {
            append(namespace).append('.')
        }
        if (!className.isNullOrEmpty()) {
            append(className)
            append(if (isStatic) "::" else "->")
        }
        append(functionName)
        append(" (")
        append(sourceFile)
        if (line >= 0) {
            append(':').append(line)
        }
        append(')')
    }

    override fun toString(): String = format()
}
