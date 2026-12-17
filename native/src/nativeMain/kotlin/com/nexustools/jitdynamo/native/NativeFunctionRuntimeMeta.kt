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
internal class NativeFunctionRuntimeMeta(
    val unit: NativeCompiledUnit,
    val icSlots: Array<DynamoPolymorphicIC>,
    val classHierarchy: NativeClassHierarchyTable? = null
) : AutoCloseable {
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

    private val cacheLock = NativeConditionLock()
    private var regexCache: Array<Any?>? = null
    private var formatTemplateCache: Array<Any?>? = null
    private var precompiledArtifactCache: Array<Any?>? = null

    fun resolveRegex(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val cached = cacheLock.withLock { regexCache?.get(constIndex) }
        if (cached != null) return cached
        val descriptors = function.constantPool.regexDescriptors
        val resolved = hooks.resolvePrecompiledRegex(descriptors[constIndex])
        return cacheLock.withLock {
            val cache = regexCache ?: arrayOfNulls<Any?>(descriptors.size).also { regexCache = it }
            val existing = cache[constIndex]
            if (existing != null) existing else {
                cache[constIndex] = resolved
                resolved
            }
        }
    }

    fun resolveFormatTemplate(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val cached = cacheLock.withLock { formatTemplateCache?.get(constIndex) }
        if (cached != null) return cached
        val descriptors = function.constantPool.formatTemplates
        val resolved = hooks.resolveFormatTemplate(descriptors[constIndex])
        return cacheLock.withLock {
            val cache = formatTemplateCache ?: arrayOfNulls<Any?>(descriptors.size).also {
                formatTemplateCache = it
            }
            val existing = cache[constIndex]
            if (existing != null) existing else {
                cache[constIndex] = resolved
                resolved
            }
        }
    }

    fun resolvePrecompiledArtifact(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val cached = cacheLock.withLock { precompiledArtifactCache?.get(constIndex) }
        if (cached != null) return cached
        val descriptors = function.constantPool.precompiledArtifacts
        val resolved = hooks.resolvePrecompiledArtifact(descriptors[constIndex])
        return cacheLock.withLock {
            val cache = precompiledArtifactCache ?: arrayOfNulls<Any?>(descriptors.size).also {
                precompiledArtifactCache = it
            }
            val existing = cache[constIndex]
            if (existing != null) existing else {
                cache[constIndex] = resolved
                resolved
            }
        }
    }

    fun blockHasCatchInstruction(targetBlockId: Int): Boolean {
        val instrs = function.blocks[targetBlockId].instructions
        for (i in instrs.indices) {
            if (instrs[i].opcode == DynamoOpcode.CATCH_EXCEPTION) return true
        }
        return false
    }

    fun clearCaches() {
        cacheLock.withLock {
            regexCache = null
            formatTemplateCache = null
            precompiledArtifactCache = null
        }
    }

    override fun close() {
        clearCaches()
        cacheLock.close()
    }
}
