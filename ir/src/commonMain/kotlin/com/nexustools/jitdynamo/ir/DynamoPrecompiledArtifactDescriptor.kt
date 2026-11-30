package com.nexustools.jitdynamo.ir

/**
 * Precompiled artifact descriptor stored in [DynamoConstantPool.precompiledArtifacts] and
 * [DynamoModule.precompiledArtifactPool].
 */
data class DynamoPrecompiledArtifactDescriptor(
    val kindTag: String,
    val key: String,
    val payload: Map<String, Any?> = emptyMap(),
    val binaryPayload: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DynamoPrecompiledArtifactDescriptor) return false
        return kindTag == other.kindTag &&
            key == other.key &&
            payload == other.payload &&
            binaryPayload.contentEquals(other.binaryPayload)
    }

    override fun hashCode(): Int {
        var result = kindTag.hashCode()
        result = 31 * result + key.hashCode()
        result = 31 * result + payload.hashCode()
        result = 31 * result + binaryPayload.contentHashCode()
        return result
    }
}
