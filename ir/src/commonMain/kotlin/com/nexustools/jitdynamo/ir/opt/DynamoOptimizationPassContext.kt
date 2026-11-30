package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Read-only analysis snapshot and constant-pool interning utilities supplied to custom
 * [DynamoIrOptimizationPass] extensions during [DynamoOptimizationPipeline] execution.
 */
class DynamoOptimizationPassContext(
    val module: DynamoModule,
    val level: DynamoOptimizationLevel,
    val intrinsics: DynamoPureIntrinsicRegistry,
    val knownConstants: Map<String, Map<Int, Any?>> = emptyMap(),
    val inferredTypes: Map<String, Map<Int, DynamoType>> = emptyMap(),
    val functionEffects: Map<String, DynamoFunctionEffects> = emptyMap(),
    val loopDepths: Map<String, IntArray> = emptyMap()
) {
    fun constantOf(functionId: String, register: Int): Any? =
        knownConstants[functionId]?.get(register)

    fun hasConstant(functionId: String, register: Int): Boolean =
        knownConstants[functionId]?.containsKey(register) == true

    fun typeOf(functionId: String, register: Int): DynamoType? =
        inferredTypes[functionId]?.get(register)

    fun effectsOf(functionId: String): DynamoFunctionEffects? =
        functionEffects[functionId]

    fun loopDepthOf(functionId: String, blockId: Int): Int =
        loopDepths[functionId]?.getOrNull(blockId) ?: 0

    fun internPrecompiledArtifact(
        fn: DynamoFunctionDecl,
        descriptor: DynamoPrecompiledArtifactDescriptor
    ): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.precompiledArtifacts
        for (i in existing.indices) {
            if (existing[i] == descriptor) return fn to i
        }
        val idx = existing.size
        val updatedPool = copyPool(fn.constantPool, precompiledArtifacts = existing + descriptor)
        return fn.copy(constantPool = updatedPool) to idx
    }

    fun internPrecompiledArtifact(
        targetModule: DynamoModule,
        descriptor: DynamoPrecompiledArtifactDescriptor
    ): Pair<DynamoModule, Int> {
        val existing = targetModule.precompiledArtifactPool
        val idx = existing.indexOf(descriptor)
        if (idx >= 0) return targetModule to idx
        return targetModule.copy(precompiledArtifactPool = existing + descriptor) to existing.size
    }

    fun internRegex(
        fn: DynamoFunctionDecl,
        descriptor: DynamoRegexDescriptor
    ): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.regexDescriptors
        for (i in existing.indices) {
            if (existing[i] == descriptor) return fn to i
        }
        val idx = existing.size
        val updatedPool = copyPool(fn.constantPool, regexDescriptors = existing + descriptor)
        return fn.copy(constantPool = updatedPool) to idx
    }

    fun internRegex(
        targetModule: DynamoModule,
        descriptor: DynamoRegexDescriptor
    ): Pair<DynamoModule, Int> {
        val existing = targetModule.compiledRegexPool
        val idx = existing.indexOf(descriptor)
        if (idx >= 0) return targetModule to idx
        return targetModule.copy(compiledRegexPool = existing + descriptor) to existing.size
    }

    fun internFormatTemplate(
        fn: DynamoFunctionDecl,
        descriptor: DynamoFormatTemplateDescriptor
    ): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.formatTemplates
        for (i in existing.indices) {
            if (existing[i] == descriptor) return fn to i
        }
        val idx = existing.size
        val updatedPool = copyPool(fn.constantPool, formatTemplates = existing + descriptor)
        return fn.copy(constantPool = updatedPool) to idx
    }

    fun internFormatTemplate(
        targetModule: DynamoModule,
        descriptor: DynamoFormatTemplateDescriptor
    ): Pair<DynamoModule, Int> {
        val existing = targetModule.formatTemplatePool
        val idx = existing.indexOf(descriptor)
        if (idx >= 0) return targetModule to idx
        return targetModule.copy(formatTemplatePool = existing + descriptor) to existing.size
    }

    fun internBytes(
        fn: DynamoFunctionDecl,
        bytes: ByteArray
    ): Pair<DynamoFunctionDecl, Int> {
        val existing = fn.constantPool.byteBlobs
        for (i in existing.indices) {
            if (existing[i].contentEquals(bytes)) return fn to i
        }
        val idx = existing.size
        val updatedPool = copyPool(fn.constantPool, byteBlobs = existing + bytes)
        return fn.copy(constantPool = updatedPool) to idx
    }

    fun internBytes(
        targetModule: DynamoModule,
        bytes: ByteArray
    ): Pair<DynamoModule, Int> {
        val existing = targetModule.byteBlobs
        for (i in existing.indices) {
            if (existing[i].contentEquals(bytes)) return targetModule to i
        }
        return targetModule.copy(byteBlobs = existing + bytes) to existing.size
    }

    fun buildLoadPrecompiledObject(
        fn: DynamoFunctionDecl,
        dst: Int,
        descriptor: DynamoPrecompiledArtifactDescriptor,
        line: Int = -1
    ): Pair<DynamoFunctionDecl, DynamoInstruction> {
        val (updatedFn, idx) = internPrecompiledArtifact(fn, descriptor)
        return updatedFn to DynamoInstruction(
            opcode = DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
            dst = dst,
            constIndex = idx,
            line = line
        )
    }

    private fun copyPool(
        pool: DynamoConstantPool,
        byteBlobs: Array<ByteArray> = pool.byteBlobs,
        regexDescriptors: Array<DynamoRegexDescriptor> = pool.regexDescriptors,
        formatTemplates: Array<DynamoFormatTemplateDescriptor> = pool.formatTemplates,
        precompiledArtifacts: Array<DynamoPrecompiledArtifactDescriptor> = pool.precompiledArtifacts
    ): DynamoConstantPool = DynamoConstantPool(
        ints = pool.ints,
        doubles = pool.doubles,
        strings = pool.strings,
        symbols = pool.symbols,
        byteBlobs = byteBlobs,
        regexDescriptors = regexDescriptors,
        formatTemplates = formatTemplates,
        precompiledArtifacts = precompiledArtifacts
    )
}
