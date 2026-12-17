package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoRegisterAllocation
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoStackTraceLine

/**
 * Compiled native machine-code artifact and frame metadata produced by [NativeIrCompiler]
 * for a single [DynamoFunctionDecl].
 */
class NativeCompiledUnit internal constructor(
    val originalFunction: DynamoFunctionDecl,
    val compiledFunction: DynamoFunctionDecl,
    val abi: NativeCallingConvention,
    val architecture: NativeArchitecture,
    val machineCode: ByteArray,
    val allocation: DynamoRegisterAllocation,
    val typePool: Array<DynamoType>,
    val paramSlotTypes: Array<DynamoType>,
    val maxArgStagingSlots: Int,
    internal val pcTable: List<NativePcFrameEntry> = emptyList(),
    val frameSlotMap: IntArray = IntArray(compiledFunction.registerCount) { it },
    val frameRegSlotCount: Int = compiledFunction.registerCount,
    val liveObjRegsByBlock: Array<IntArray> = emptyArray(),
    val moduleCalleeSlot: Int = -1
) {
    /**
     * Resolves the closest preceding [NativePcFrameEntry] for a compiled machine-code byte offset.
     */
    internal fun findFrameEntryForPc(pcOffset: Int): NativePcFrameEntry? {
        if (pcTable.isEmpty()) return null
        if (pcOffset < 0) return pcTable.firstOrNull()
        var lo = 0
        var hi = pcTable.lastIndex
        var best: NativePcFrameEntry? = null
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val entry = pcTable[mid]
            if (entry.pcOffset <= pcOffset) {
                best = entry
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best ?: pcTable.firstOrNull()
    }

    /**
     * Materializes a [DynamoStackTraceLine] on demand for the given machine-code byte offset.
     */
    fun toStackTraceLine(pcOffset: Int): DynamoStackTraceLine {
        val entry = findFrameEntryForPc(pcOffset)
        if (entry != null) {
            return entry.toStackTraceLine(compiledFunction.name)
        }
        val desc = compiledFunction.frameDescriptor
        val fallbackLine = compiledFunction.sourceSpan?.startLine ?: -1
        return if (desc != null) {
            DynamoStackTraceLine(
                functionName = desc.originalFunctionName.ifEmpty { compiledFunction.name },
                className = desc.originalClassName,
                namespace = desc.originalNamespace,
                sourceFile = desc.sourceFile,
                line = fallbackLine,
                isStatic = desc.isStatic,
                callKind = desc.callKind,
                canonicalId = desc.canonicalId
            )
        } else {
            DynamoStackTraceLine(
                functionName = compiledFunction.name,
                line = fallbackLine
            )
        }
    }
}
