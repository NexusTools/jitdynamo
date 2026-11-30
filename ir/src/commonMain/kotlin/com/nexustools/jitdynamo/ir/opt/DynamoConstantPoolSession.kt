package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor

internal class DynamoConstantPoolSession(initial: DynamoConstantPool) {
    private val ints = initial.ints.toMutableList()
    private val intMap = HashMap<Long, Int>().apply {
        ints.forEachIndexed { idx, v -> if (!containsKey(v)) put(v, idx) }
    }
    private val doubles = initial.doubles.toMutableList()
    private val doubleMap = HashMap<Long, Int>().apply {
        doubles.forEachIndexed { idx, v ->
            val bits = v.toRawBits()
            if (!containsKey(bits)) put(bits, idx)
        }
    }
    private val strings = initial.strings.toMutableList()
    private val stringMap = HashMap<String, Int>().apply {
        strings.forEachIndexed { idx, s -> if (!containsKey(s)) put(s, idx) }
    }
    private val symbols = initial.symbols.toMutableList()
    private val symbolMap = HashMap<String, Int>().apply {
        symbols.forEachIndexed { idx, s -> if (!containsKey(s)) put(s, idx) }
    }
    private var byteBlobs = initial.byteBlobs
    private var regexDescriptors = initial.regexDescriptors
    private var formatTemplates = initial.formatTemplates
    private var precompiledArtifacts = initial.precompiledArtifacts

    fun getIntOrNull(idx: Int): Long? = ints.getOrNull(idx)

    fun getDoubleOrNull(idx: Int): Double? = doubles.getOrNull(idx)

    fun getStringOrNull(idx: Int): String? = strings.getOrNull(idx)

    fun getBytesOrNull(idx: Int): ByteArray? = byteBlobs.getOrNull(idx)

    fun getPrecompiledArtifactOrNull(idx: Int): DynamoPrecompiledArtifactDescriptor? =
        precompiledArtifacts.getOrNull(idx)

    fun internInt(value: Long): Int = intMap.getOrPut(value) {
        val idx = ints.size
        ints.add(value)
        idx
    }

    fun internDouble(value: Double): Int = doubleMap.getOrPut(value.toRawBits()) {
        val idx = doubles.size
        doubles.add(value)
        idx
    }

    fun internString(value: String): Int = stringMap.getOrPut(value) {
        val idx = strings.size
        strings.add(value)
        idx
    }

    fun internSymbol(value: String): Int = symbolMap.getOrPut(value) {
        val idx = symbols.size
        symbols.add(value)
        idx
    }

    fun internBytes(bytes: ByteArray): Int {
        for (i in byteBlobs.indices) {
            if (byteBlobs[i].contentEquals(bytes)) return i
        }
        val idx = byteBlobs.size
        byteBlobs = byteBlobs + bytes
        return idx
    }

    fun internRegex(descriptor: DynamoRegexDescriptor): Int {
        for (i in regexDescriptors.indices) {
            if (regexDescriptors[i] == descriptor) return i
        }
        val idx = regexDescriptors.size
        regexDescriptors = regexDescriptors + descriptor
        return idx
    }

    fun internFormatTemplate(descriptor: DynamoFormatTemplateDescriptor): Int {
        for (i in formatTemplates.indices) {
            if (formatTemplates[i] == descriptor) return i
        }
        val idx = formatTemplates.size
        formatTemplates = formatTemplates + descriptor
        return idx
    }

    fun internPrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Int {
        for (i in precompiledArtifacts.indices) {
            if (precompiledArtifacts[i] == descriptor) return i
        }
        val idx = precompiledArtifacts.size
        precompiledArtifacts = precompiledArtifacts + descriptor
        return idx
    }

    fun mergePoolFrom(other: DynamoConstantPool): PoolRemap {
        val intMapOther = IntArray(other.ints.size) { i -> internInt(other.ints[i]) }
        val doubleMapOther = IntArray(other.doubles.size) { i -> internDouble(other.doubles[i]) }
        val stringMapOther = IntArray(other.strings.size) { i -> internString(other.strings[i]) }
        val symbolMapOther = IntArray(other.symbols.size) { i -> internSymbol(other.symbols[i]) }
        val bytesMapOther = IntArray(other.byteBlobs.size) { i -> internBytes(other.byteBlobs[i]) }
        val regexMapOther = IntArray(other.regexDescriptors.size) { i -> internRegex(other.regexDescriptors[i]) }
        val formatMapOther = IntArray(other.formatTemplates.size) { i -> internFormatTemplate(other.formatTemplates[i]) }
        val artifactMapOther = IntArray(other.precompiledArtifacts.size) { i ->
            internPrecompiledArtifact(other.precompiledArtifacts[i])
        }
        return PoolRemap(
            intMap = intMapOther,
            doubleMap = doubleMapOther,
            stringMap = stringMapOther,
            symbolMap = symbolMapOther,
            bytesMap = bytesMapOther,
            regexMap = regexMapOther,
            formatMap = formatMapOther,
            precompiledArtifactMap = artifactMapOther
        )
    }

    fun constI32(dst: Int, value: Int, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_I32,
        dst = dst,
        constIndex = internInt(value.toLong()),
        immLong = value.toLong(),
        line = line
    )

    fun constI64(dst: Int, value: Long, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_I64,
        dst = dst,
        constIndex = internInt(value),
        immLong = value,
        line = line
    )

    fun constF64(dst: Int, value: Double, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_F64,
        dst = dst,
        constIndex = internDouble(value),
        immDouble = value,
        line = line
    )

    fun constBool(dst: Int, value: Boolean, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_BOOL,
        dst = dst,
        immBool = value,
        line = line
    )

    fun constStr(dst: Int, value: String, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_STR,
        dst = dst,
        constIndex = internString(value),
        line = line
    )

    fun constNull(dst: Int, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_NULL,
        dst = dst,
        line = line
    )

    fun constBytes(dst: Int, value: ByteArray, line: Int = -1): DynamoInstruction = DynamoInstruction(
        DynamoOpcode.CONST_BYTES,
        dst = dst,
        constIndex = internBytes(value),
        line = line
    )

    fun build(): DynamoConstantPool = DynamoConstantPool(
        ints = ints.toLongArray(),
        doubles = doubles.toDoubleArray(),
        strings = strings.toTypedArray(),
        symbols = symbols.toTypedArray(),
        byteBlobs = byteBlobs,
        regexDescriptors = regexDescriptors,
        formatTemplates = formatTemplates,
        precompiledArtifacts = precompiledArtifacts
    )
}

internal class PoolRemap(
    val intMap: IntArray,
    val doubleMap: IntArray,
    val stringMap: IntArray,
    val symbolMap: IntArray,
    val bytesMap: IntArray,
    val regexMap: IntArray,
    val formatMap: IntArray,
    val precompiledArtifactMap: IntArray
)
