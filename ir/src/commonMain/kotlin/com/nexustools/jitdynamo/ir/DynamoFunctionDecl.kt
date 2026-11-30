package com.nexustools.jitdynamo.ir

/**
 * Compiled IR unit representing a function, method, constructor, closure, or script entrypoint.
 */
data class DynamoFunctionDecl(
    val id: String,
    val name: String,
    val params: List<DynamoParamDecl> = emptyList(),
    val returnType: DynamoType = DynamoType.Dynamic,
    val isAsync: Boolean = false,
    val isGenerator: Boolean = false,
    val captureNames: List<String> = emptyList(),
    val captureIsByRef: BooleanArray = BooleanArray(0),
    val blocks: List<DynamoBasicBlock>,
    val tryRegions: List<DynamoTryRegion> = emptyList(),
    val registerCount: Int,
    val registerTypes: List<DynamoType>,
    val constantPool: DynamoConstantPool = DynamoConstantPool.EMPTY,
    val icSlotNames: List<String> = emptyList(),
    val nestedFunctions: List<DynamoFunctionDecl> = emptyList(),
    val sourceSpan: DynamoSourceSpan? = null,
    val visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    val isExported: Boolean = true,
    val typeParameters: List<String> = emptyList(),
    val effects: DynamoFunctionEffects = DynamoFunctionEffects(),
    val reflection: DynamoReflectionMetadata? = null,
    val frameDescriptor: DynamoStackFrameDescriptor? = null,
    val annotations: List<DynamoAnnotation> = emptyList(),
    val docComment: String? = null
) {
    internal fun collectWithNested(out: MutableList<DynamoFunctionDecl>) {
        out.add(this)
        for (nested in nestedFunctions) {
            nested.collectWithNested(out)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DynamoFunctionDecl) return false
        return id == other.id &&
            name == other.name &&
            params == other.params &&
            returnType == other.returnType &&
            isAsync == other.isAsync &&
            isGenerator == other.isGenerator &&
            captureNames == other.captureNames &&
            captureIsByRef.contentEquals(other.captureIsByRef) &&
            blocks == other.blocks &&
            tryRegions == other.tryRegions &&
            registerCount == other.registerCount &&
            registerTypes == other.registerTypes &&
            constantPool == other.constantPool &&
            icSlotNames == other.icSlotNames &&
            nestedFunctions == other.nestedFunctions &&
            sourceSpan == other.sourceSpan &&
            visibility == other.visibility &&
            isExported == other.isExported &&
            typeParameters == other.typeParameters &&
            effects == other.effects &&
            reflection == other.reflection &&
            frameDescriptor == other.frameDescriptor &&
            annotations == other.annotations &&
            docComment == other.docComment
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + params.hashCode()
        result = 31 * result + returnType.hashCode()
        result = 31 * result + isAsync.hashCode()
        result = 31 * result + isGenerator.hashCode()
        result = 31 * result + captureNames.hashCode()
        result = 31 * result + captureIsByRef.contentHashCode()
        result = 31 * result + blocks.hashCode()
        result = 31 * result + tryRegions.hashCode()
        result = 31 * result + registerCount
        result = 31 * result + registerTypes.hashCode()
        result = 31 * result + constantPool.hashCode()
        result = 31 * result + icSlotNames.hashCode()
        result = 31 * result + nestedFunctions.hashCode()
        result = 31 * result + (sourceSpan?.hashCode() ?: 0)
        result = 31 * result + visibility.hashCode()
        result = 31 * result + isExported.hashCode()
        result = 31 * result + typeParameters.hashCode()
        result = 31 * result + effects.hashCode()
        result = 31 * result + (reflection?.hashCode() ?: 0)
        result = 31 * result + (frameDescriptor?.hashCode() ?: 0)
        result = 31 * result + annotations.hashCode()
        result = 31 * result + (docComment?.hashCode() ?: 0)
        return result
    }
}
