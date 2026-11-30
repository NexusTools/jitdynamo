package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * Per-function runtime metadata shared between direct native-to-native frames and
 * C-ABI trampolines, including IC slots, type pool, try regions, PC table, and precompiled artifact caches.
 */
class NativeFunctionRuntimeMeta(
    val unit: NativeCompiledUnit,
    val icSlots: Array<DynamoPolymorphicIC>,
    val classHierarchy: NativeClassHierarchyTable? = null
) {
    val function: DynamoFunctionDecl = unit.compiledFunction
    val typePool: Array<DynamoType> = unit.typePool
    val sortedTryRegions: List<DynamoTryRegion> =
        function.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
    val hasFinallyRegions: Boolean = sortedTryRegions.any { it.finallyBlock >= 0 }

    val nestedLookup: Map<String, DynamoFunctionDecl> = buildMap {
        for (nested in function.nestedFunctions) {
            put(nested.id, nested)
            put(nested.name, nested)
        }
    }

    private var regexCache: Array<Any?>? = null
    private var formatTemplateCache: Array<Any?>? = null
    private var precompiledArtifactCache: Array<Any?>? = null

    fun resolveRegex(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val descriptors = function.constantPool.regexDescriptors
        val cache = regexCache ?: arrayOfNulls<Any?>(descriptors.size).also { regexCache = it }
        cache[constIndex]?.let { return it }
        val resolved = hooks.resolvePrecompiledRegex(descriptors[constIndex])
        cache[constIndex] = resolved
        return resolved
    }

    fun resolveFormatTemplate(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val descriptors = function.constantPool.formatTemplates
        val cache = formatTemplateCache ?: arrayOfNulls<Any?>(descriptors.size).also { formatTemplateCache = it }
        cache[constIndex]?.let { return it }
        val resolved = hooks.resolveFormatTemplate(descriptors[constIndex])
        cache[constIndex] = resolved
        return resolved
    }

    fun resolvePrecompiledArtifact(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val descriptors = function.constantPool.precompiledArtifacts
        val cache = precompiledArtifactCache ?: arrayOfNulls<Any?>(descriptors.size).also {
            precompiledArtifactCache = it
        }
        cache[constIndex]?.let { return it }
        val resolved = hooks.resolvePrecompiledArtifact(descriptors[constIndex])
        cache[constIndex] = resolved
        return resolved
    }

    fun blockHasCatchInstruction(targetBlockId: Int): Boolean {
        val instrs = function.blocks[targetBlockId].instructions
        for (i in instrs.indices) {
            if (instrs[i].opcode == DynamoOpcode.CATCH_EXCEPTION) return true
        }
        return false
    }

    fun clearCaches() {
        regexCache = null
        formatTemplateCache = null
        precompiledArtifactCache = null
    }
}
