package com.nexustools.jitdynamo.wasm

/**
 * Host reply to a [WasmHostSyscallRequest].
 *
 * Named syscalls return [value]; arena syscalls return [replyLength] and the [replyBytes] written
 * into the response window. A non-null [errorType] signals a guest-visible exception (for example a
 * denied capability) that is routed into the plugin's enclosing `try/catch` region.
 */
class WasmHostSyscallReply(
    val value: Any? = null,
    val replyLength: Int = 0,
    replyBytes: ByteArray = ByteArray(0),
    val errorType: String? = null,
    val errorMessage: String? = null
) {
    val replyBytes: ByteArray = replyBytes.copyOf()

    val isError: Boolean
        get() = errorType != null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WasmHostSyscallReply) return false
        return value == other.value &&
            replyLength == other.replyLength &&
            replyBytes.contentEquals(other.replyBytes) &&
            errorType == other.errorType &&
            errorMessage == other.errorMessage
    }

    override fun hashCode(): Int {
        var result = value?.hashCode() ?: 0
        result = 31 * result + replyLength
        result = 31 * result + replyBytes.contentHashCode()
        result = 31 * result + (errorType?.hashCode() ?: 0)
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "WasmHostSyscallReply(value=$value, replyLength=$replyLength, replyBytes=${replyBytes.size}B, " +
            "errorType=$errorType, errorMessage=$errorMessage)"
}
