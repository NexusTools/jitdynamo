package com.nexustools.jitdynamo.ir

/**
 * Deduplicated per-function constant and symbol pools referenced by [DynamoInstruction] indices.
 */
class DynamoConstantPool(
    val ints: LongArray = LongArray(0),
    val doubles: DoubleArray = DoubleArray(0),
    val strings: Array<String> = emptyArray(),
    val symbols: Array<String> = emptyArray(),
    val byteBlobs: Array<ByteArray> = emptyArray(),
    val regexDescriptors: Array<DynamoRegexDescriptor> = emptyArray(),
    val formatTemplates: Array<DynamoFormatTemplateDescriptor> = emptyArray(),
    val precompiledArtifacts: Array<DynamoPrecompiledArtifactDescriptor> = emptyArray()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DynamoConstantPool) return false
        if (!ints.contentEquals(other.ints)) return false
        if (!doubles.contentEquals(other.doubles)) return false
        if (!strings.contentEquals(other.strings)) return false
        if (!symbols.contentEquals(other.symbols)) return false
        if (byteBlobs.size != other.byteBlobs.size) return false
        for (i in byteBlobs.indices) {
            if (!byteBlobs[i].contentEquals(other.byteBlobs[i])) return false
        }
        if (!regexDescriptors.contentEquals(other.regexDescriptors)) return false
        if (!formatTemplates.contentEquals(other.formatTemplates)) return false
        if (!precompiledArtifacts.contentEquals(other.precompiledArtifacts)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = ints.contentHashCode()
        result = 31 * result + doubles.contentHashCode()
        result = 31 * result + strings.contentHashCode()
        result = 31 * result + symbols.contentHashCode()
        var blobHash = 1
        for (blob in byteBlobs) {
            blobHash = 31 * blobHash + blob.contentHashCode()
        }
        result = 31 * result + blobHash
        result = 31 * result + regexDescriptors.contentHashCode()
        result = 31 * result + formatTemplates.contentHashCode()
        result = 31 * result + precompiledArtifacts.contentHashCode()
        return result
    }

    companion object {
        val EMPTY = DynamoConstantPool()
    }
}
