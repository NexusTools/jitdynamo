package com.nexustools.jitdynamo.ir

/**
 * Ergonomic CFG and virtual-register builder for constructing a [DynamoFunctionDecl].
 */
class DynamoIrBuilder(
    val id: String,
    val name: String = id,
    val params: List<DynamoParamDecl> = emptyList(),
    val returnType: DynamoType = DynamoType.Dynamic,
    val isAsync: Boolean = false,
    val isGenerator: Boolean = false,
    val captureNames: List<String> = emptyList(),
    val captureIsByRef: BooleanArray = BooleanArray(captureNames.size),
    val sourceSpan: DynamoSourceSpan? = null,
    var visibility: DynamoVisibility = DynamoVisibility.PUBLIC,
    var isExported: Boolean = true,
    var typeParameters: List<String> = emptyList(),
    var effects: DynamoFunctionEffects = DynamoFunctionEffects(),
    var reflection: DynamoReflectionMetadata? = null,
    var frameDescriptor: DynamoStackFrameDescriptor? = null,
    var annotations: List<DynamoAnnotation> = emptyList(),
    var docComment: String? = null
) {
    private class MutableBlock(
        val id: Int,
        val label: String,
        val instructions: ArrayList<DynamoInstruction> = ArrayList()
    )

    private val regTypes = ArrayList<DynamoType>()
    private val blocks = ArrayList<MutableBlock>()
    private var currentBlockId: Int = -1

    private val intPool = ArrayList<Long>()
    private val intMap = HashMap<Long, Int>()
    private val doublePool = ArrayList<Double>()
    private val doubleMap = HashMap<Long, Int>()
    private val stringPool = ArrayList<String>()
    private val stringMap = HashMap<String, Int>()
    private val symbolPool = ArrayList<String>()
    private val symbolMap = HashMap<String, Int>()
    private val byteBlobPool = ArrayList<ByteArray>()
    private val byteBlobMap = HashMap<Int, ArrayList<Int>>()
    private val regexDescriptorPool = ArrayList<DynamoRegexDescriptor>()
    private val regexDescriptorMap = HashMap<DynamoRegexDescriptor, Int>()
    private val formatTemplatePool = ArrayList<DynamoFormatTemplateDescriptor>()
    private val formatTemplateMap = HashMap<DynamoFormatTemplateDescriptor, Int>()
    private val precompiledArtifactPool = ArrayList<DynamoPrecompiledArtifactDescriptor>()
    private val precompiledArtifactMap = HashMap<DynamoPrecompiledArtifactDescriptor, Int>()

    private val icSlotNames = ArrayList<String>()
    private val tryRegions = ArrayList<DynamoTryRegion>()
    private val nestedFunctions = ArrayList<DynamoFunctionDecl>()

    val registerCount: Int
        get() = regTypes.size

    val blockCount: Int
        get() = blocks.size

    fun allocReg(type: DynamoType = DynamoType.Dynamic): Int {
        val reg = regTypes.size
        regTypes.add(type)
        return reg
    }

    fun regType(reg: Int): DynamoType {
        require(reg in regTypes.indices) { "Register index out of bounds: $reg" }
        return regTypes[reg]
    }

    fun setRegType(reg: Int, type: DynamoType) {
        require(reg in regTypes.indices) { "Register index out of bounds: $reg" }
        regTypes[reg] = type
    }

    fun addInt(value: Long): Int =
        intMap.getOrPut(value) {
            val idx = intPool.size
            intPool.add(value)
            idx
        }

    fun addDouble(value: Double): Int =
        doubleMap.getOrPut(value.toRawBits()) {
            val idx = doublePool.size
            doublePool.add(value)
            idx
        }

    fun addString(value: String): Int =
        stringMap.getOrPut(value) {
            val idx = stringPool.size
            stringPool.add(value)
            idx
        }

    fun addSymbol(name: String): Int =
        symbolMap.getOrPut(name) {
            val idx = symbolPool.size
            symbolPool.add(name)
            idx
        }

    fun addByteBlob(bytes: ByteArray): Int {
        val hash = bytes.contentHashCode()
        val candidates = byteBlobMap.getOrPut(hash) { ArrayList() }
        for (idx in candidates) {
            if (byteBlobPool[idx].contentEquals(bytes)) {
                return idx
            }
        }
        val idx = byteBlobPool.size
        byteBlobPool.add(bytes.copyOf())
        candidates.add(idx)
        return idx
    }

    fun addRegexDescriptor(descriptor: DynamoRegexDescriptor): Int =
        regexDescriptorMap.getOrPut(descriptor) {
            val idx = regexDescriptorPool.size
            regexDescriptorPool.add(descriptor)
            idx
        }

    fun addFormatTemplate(template: DynamoFormatTemplateDescriptor): Int =
        formatTemplateMap.getOrPut(template) {
            val idx = formatTemplatePool.size
            formatTemplatePool.add(template)
            idx
        }

    fun addPrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Int {
        val copy = descriptor.copy(binaryPayload = descriptor.binaryPayload.copyOf())
        return precompiledArtifactMap.getOrPut(copy) {
            val idx = precompiledArtifactPool.size
            precompiledArtifactPool.add(copy)
            idx
        }
    }

    fun allocIcSlot(name: String): Int {
        val slot = icSlotNames.size
        icSlotNames.add(name)
        return slot
    }

    fun createBlock(label: String = "bb${blocks.size}"): Int {
        val blockId = blocks.size
        blocks.add(MutableBlock(blockId, label))
        if (currentBlockId < 0) {
            currentBlockId = blockId
        }
        return blockId
    }

    fun switchToBlock(blockId: Int) {
        require(blockId in blocks.indices) { "Basic block ID out of bounds: $blockId" }
        currentBlockId = blockId
    }

    fun currentBlock(): Int {
        if (currentBlockId < 0) {
            return createBlock("entry")
        }
        return currentBlockId
    }

    fun blockHasTerminator(blockId: Int = currentBlock()): Boolean {
        require(blockId in blocks.indices) { "Basic block ID out of bounds: $blockId" }
        return blocks[blockId].instructions.lastOrNull()?.opcode?.isTerminator() == true
    }

    fun emit(instruction: DynamoInstruction): DynamoInstruction {
        val blockId = currentBlock()
        blocks[blockId].instructions.add(instruction)
        return instruction
    }

    fun nop(line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.NOP, line = line))

    fun move(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.MOVE, dst = dst, srcA = src, line = line))

    fun constI32(dst: Int, value: Int, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.CONST_I32,
                dst = dst,
                constIndex = addInt(value.toLong()),
                immLong = value.toLong(),
                line = line
            )
        )

    fun constI64(dst: Int, value: Long, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.CONST_I64,
                dst = dst,
                constIndex = addInt(value),
                immLong = value,
                line = line
            )
        )

    fun constF64(dst: Int, value: Double, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.CONST_F64,
                dst = dst,
                constIndex = addDouble(value),
                immDouble = value,
                line = line
            )
        )

    fun constBool(dst: Int, value: Boolean, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONST_BOOL, dst = dst, immBool = value, line = line))

    fun constStr(dst: Int, value: String, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONST_STR, dst = dst, constIndex = addString(value), line = line))

    fun constBytes(dst: Int, bytes: ByteArray, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONST_BYTES, dst = dst, constIndex = addByteBlob(bytes), line = line))

    fun loadPrecompiledRegex(dst: Int, descriptor: DynamoRegexDescriptor, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.LOAD_PRECOMPILED_REGEX,
                dst = dst,
                constIndex = addRegexDescriptor(descriptor),
                line = line
            )
        )

    fun loadFormatTemplate(dst: Int, template: DynamoFormatTemplateDescriptor, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.LOAD_FORMAT_TEMPLATE,
                dst = dst,
                constIndex = addFormatTemplate(template),
                line = line
            )
        )

    fun loadPrecompiledObject(dst: Int, descriptor: DynamoPrecompiledArtifactDescriptor, line: Int = 0): Int {
        val index = addPrecompiledArtifact(descriptor)
        emit(
            DynamoInstruction(
                DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
                dst = dst,
                constIndex = index,
                line = line
            )
        )
        return index
    }

    fun strConcatN(dst: Int, partRegs: IntArray, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.STR_CONCAT_N, dst = dst, argRegs = partRegs.copyOf(), line = line))

    fun constNull(dst: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONST_NULL, dst = dst, line = line))

    fun loadParam(dst: Int, paramIndex: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = dst, immLong = paramIndex.toLong(), line = line))

    fun loadThis(dst: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.LOAD_THIS, dst = dst, line = line))

    fun addI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ADD_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun subI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SUB_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun mulI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.MUL_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun divI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DIV_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun remI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.REM_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun negI64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.NEG_I64, dst = dst, srcA = src, line = line))

    fun andI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.AND_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun orI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.OR_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun xorI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.XOR_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun shlI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SHL_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun shrI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SHR_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun ushrI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.USHR_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun cmpI64(dst: Int, lhs: Int, rhs: Int, predicate: DynamoCmpPredicate, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CMP_I64, dst = dst, srcA = lhs, srcB = rhs, predicate = predicate, line = line))

    fun addF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ADD_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun subF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SUB_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun mulF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.MUL_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun divF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DIV_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun remF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.REM_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun negF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.NEG_F64, dst = dst, srcA = src, line = line))

    fun cmpF64(dst: Int, lhs: Int, rhs: Int, predicate: DynamoCmpPredicate, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CMP_F64, dst = dst, srcA = lhs, srcB = rhs, predicate = predicate, line = line))

    fun convI64ToF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONV_I64_F64, dst = dst, srcA = src, line = line))

    fun convF64ToI64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONV_F64_I64, dst = dst, srcA = src, line = line))

    fun convI32ToI64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONV_I32_I64, dst = dst, srcA = src, line = line))

    fun convI64ToI32(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONV_I64_I32, dst = dst, srcA = src, line = line))

    fun addI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ADD_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun subI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SUB_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun mulI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.MUL_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun divI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DIV_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun remI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.REM_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun negI32(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.NEG_I32, dst = dst, srcA = src, line = line))

    fun andI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.AND_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun orI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.OR_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun xorI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.XOR_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun shlI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SHL_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun shrI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SHR_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun ushrI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.USHR_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun cmpI32(dst: Int, lhs: Int, rhs: Int, predicate: DynamoCmpPredicate, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CMP_I32, dst = dst, srcA = lhs, srcB = rhs, predicate = predicate, line = line))

    fun convI32ToF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONV_I32_F64, dst = dst, srcA = src, line = line))

    fun convF64ToI32(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONV_F64_I32, dst = dst, srcA = src, line = line))

    fun f64ToBitsI64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.F64_TO_BITS_I64, dst = dst, srcA = src, line = line))

    fun i64BitsToF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.I64_BITS_TO_F64, dst = dst, srcA = src, line = line))

    fun selectI32(dst: Int, trueVal: Int, falseVal: Int, cond: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SELECT_I32, dst = dst, srcA = trueVal, srcB = falseVal, srcC = cond, line = line))

    fun selectI64(dst: Int, trueVal: Int, falseVal: Int, cond: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SELECT_I64, dst = dst, srcA = trueVal, srcB = falseVal, srcC = cond, line = line))

    fun selectF64(dst: Int, trueVal: Int, falseVal: Int, cond: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SELECT_F64, dst = dst, srcA = trueVal, srcB = falseVal, srcC = cond, line = line))

    fun sqrtF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SQRT_F64, dst = dst, srcA = src, line = line))

    fun absF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ABS_F64, dst = dst, srcA = src, line = line))

    fun minF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.MIN_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun maxF64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.MAX_F64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun floorF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.FLOOR_F64, dst = dst, srcA = src, line = line))

    fun ceilF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CEIL_F64, dst = dst, srcA = src, line = line))

    fun truncF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.TRUNC_F64, dst = dst, srcA = src, line = line))

    fun copysignF64(dst: Int, magnitude: Int, sign: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.COPYSIGN_F64, dst = dst, srcA = magnitude, srcB = sign, line = line))

    fun fmaF64(dst: Int, a: Int, b: Int, c: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.FMA_F64, dst = dst, srcA = a, srcB = b, srcC = c, line = line))

    fun expF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.EXP_F64, dst = dst, srcA = src, line = line))

    fun expm1F64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.EXPM1_F64, dst = dst, srcA = src, line = line))

    fun logF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.LOG_F64, dst = dst, srcA = src, line = line))

    fun log1pF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.LOG1P_F64, dst = dst, srcA = src, line = line))

    fun powF64(dst: Int, base: Int, exponent: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.POW_F64, dst = dst, srcA = base, srcB = exponent, line = line))

    fun sinF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SIN_F64, dst = dst, srcA = src, line = line))

    fun cosF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.COS_F64, dst = dst, srcA = src, line = line))

    fun tanhF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.TANH_F64, dst = dst, srcA = src, line = line))

    fun sinhF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SINH_F64, dst = dst, srcA = src, line = line))

    fun coshF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.COSH_F64, dst = dst, srcA = src, line = line))

    fun atan2F64(dst: Int, y: Int, x: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ATAN2_F64, dst = dst, srcA = y, srcB = x, line = line))

    fun erfF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ERF_F64, dst = dst, srcA = src, line = line))

    fun hypotF64(dst: Int, x: Int, y: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.HYPOT_F64, dst = dst, srcA = x, srcB = y, line = line))

    fun memLoadF64(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_F64,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memStoreF64(
        offsetReg: Int,
        valueReg: Int,
        baseReg: Int = -1,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_STORE_F64,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = valueReg,
            immLong = DynamoMemoryFlags.encode(false, byteScale, regionId),
            line = line
        )
    )

    fun memLoadI32(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_I32,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memStoreI32(
        offsetReg: Int,
        valueReg: Int,
        baseReg: Int = -1,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_STORE_I32,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = valueReg,
            immLong = DynamoMemoryFlags.encode(false, byteScale, regionId),
            line = line
        )
    )

    fun memLoadI64(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_I64,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memStoreI64(
        offsetReg: Int,
        valueReg: Int,
        baseReg: Int = -1,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_STORE_I64,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = valueReg,
            immLong = DynamoMemoryFlags.encode(false, byteScale, regionId),
            line = line
        )
    )

    fun memLoadU8(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_U8,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memStoreU8(
        offsetReg: Int,
        valueReg: Int,
        baseReg: Int = -1,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_STORE_U8,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = valueReg,
            immLong = DynamoMemoryFlags.encode(false, byteScale, regionId),
            line = line
        )
    )

    fun memCopy(
        dstOffsetReg: Int,
        srcOffsetReg: Int,
        byteLenReg: Int,
        dstBaseReg: Int = -1,
        srcBaseReg: Int = -1,
        flags: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        if (dstBaseReg < 0 && srcBaseReg < 0) {
            DynamoInstruction(
                DynamoOpcode.MEM_COPY,
                srcA = dstOffsetReg,
                srcB = srcOffsetReg,
                srcC = byteLenReg,
                immLong = flags,
                line = line
            )
        } else {
            DynamoInstruction(
                DynamoOpcode.MEM_COPY,
                srcA = dstBaseReg,
                srcB = srcBaseReg,
                srcC = byteLenReg,
                argRegs = intArrayOf(dstOffsetReg, srcOffsetReg),
                immLong = flags,
                line = line
            )
        }
    )

    fun memFill(
        offsetReg: Int,
        byteLenReg: Int,
        valueReg: Int = -1,
        baseReg: Int = -1,
        immFillByte: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_FILL,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = byteLenReg,
            argRegs = if (valueReg >= 0) intArrayOf(valueReg) else DynamoInstruction.EMPTY_INT_ARRAY,
            immLong = ((immFillByte.toLong() and 0xFFL) shl 8) or (regionId shl 16),
            line = line
        )
    )

    fun memLen(
        dst: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LEN,
            dst = dst,
            srcA = baseReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memLoadI8(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_I8,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memLoadI16(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_I16,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memLoadU16(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_U16,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memLoadF32(
        dst: Int,
        offsetReg: Int,
        baseReg: Int = -1,
        readOnly: Boolean = false,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_LOAD_F32,
            dst = dst,
            srcA = baseReg,
            srcB = offsetReg,
            immLong = DynamoMemoryFlags.encode(readOnly, byteScale, regionId),
            line = line
        )
    )

    fun memStoreI16(
        offsetReg: Int,
        valueReg: Int,
        baseReg: Int = -1,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_STORE_I16,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = valueReg,
            immLong = DynamoMemoryFlags.encode(false, byteScale, regionId),
            line = line
        )
    )

    fun memStoreF32(
        offsetReg: Int,
        valueReg: Int,
        baseReg: Int = -1,
        byteScale: Int = 0,
        regionId: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_STORE_F32,
            srcA = baseReg,
            srcB = offsetReg,
            srcC = valueReg,
            immLong = DynamoMemoryFlags.encode(false, byteScale, regionId),
            line = line
        )
    )

    fun memGrow(
        dst: Int,
        deltaBytesReg: Int,
        baseReg: Int = -1,
        maxBytes: Long = 0L,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.MEM_GROW,
            dst = dst,
            srcA = baseReg,
            srcB = deltaBytesReg,
            immLong = maxBytes,
            line = line
        )
    )

    fun udivI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.UDIV_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun uremI32(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.UREM_I32, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun udivI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.UDIV_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun uremI64(dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.UREM_I64, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun cmpU32(dst: Int, lhs: Int, rhs: Int, predicate: DynamoCmpPredicate, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CMP_U32, dst = dst, srcA = lhs, srcB = rhs, predicate = predicate, line = line))

    fun cmpU64(dst: Int, lhs: Int, rhs: Int, predicate: DynamoCmpPredicate, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CMP_U64, dst = dst, srcA = lhs, srcB = rhs, predicate = predicate, line = line))

    fun f64ToF32(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.F64_TO_F32, dst = dst, srcA = src, line = line))

    fun f32ToF64(dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.F32_TO_F64, dst = dst, srcA = src, line = line))

    fun callIndirectTable(
        dst: Int,
        tableName: String,
        indexReg: Int,
        argRegs: IntArray = IntArray(0),
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.CALL_INDIRECT_TABLE,
            dst = dst,
            srcA = indexReg,
            symbolIndex = addSymbol(tableName),
            argRegs = argRegs.copyOf(),
            line = line
        )
    )

    fun hostSyscall(
        dst: Int,
        target: String,
        argRegs: IntArray = IntArray(0),
        capId: Int = 0,
        opId: Int = 0,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.HOST_SYSCALL,
            dst = dst,
            symbolIndex = addSymbol(target),
            immLong = (capId.toLong() shl 32) or (opId.toLong() and 0xFFFFFFFFL),
            immBool = false,
            argRegs = argRegs.copyOf(),
            line = line
        )
    )

    fun hostSyscallArena(
        dst: Int,
        target: String,
        capId: Int,
        opId: Int,
        reqOffReg: Int,
        reqLenReg: Int,
        respOffReg: Int,
        respCapReg: Int,
        line: Int = -1
    ): DynamoInstruction = emit(
        DynamoInstruction(
            DynamoOpcode.HOST_SYSCALL,
            dst = dst,
            srcA = reqOffReg,
            srcB = reqLenReg,
            srcC = respOffReg,
            symbolIndex = addSymbol(target),
            immLong = (capId.toLong() shl 32) or (opId.toLong() and 0xFFFFFFFFL),
            immBool = true,
            argRegs = intArrayOf(respCapReg),
            line = line
        )
    )

    fun box(dst: Int, src: Int, typeArg: DynamoType? = null, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.BOX, dst = dst, srcA = src, typeArg = typeArg, line = line))

    fun unbox(dst: Int, src: Int, typeArg: DynamoType, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.UNBOX, dst = dst, srcA = src, typeArg = typeArg, line = line))

    fun dynBinary(opcode: DynamoOpcode, dst: Int, lhs: Int, rhs: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(opcode, dst = dst, srcA = lhs, srcB = rhs, line = line))

    fun dynUnary(opcode: DynamoOpcode, dst: Int, src: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(opcode, dst = dst, srcA = src, line = line))

    fun dynInstanceOf(dst: Int, value: Int, targetReg: Int = -1, typeName: String? = null, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.DYN_INSTANCEOF,
                dst = dst,
                srcA = value,
                srcB = targetReg,
                symbolIndex = if (typeName != null) addSymbol(typeName) else -1,
                line = line
            )
        )

    fun dynCast(dst: Int, src: Int, targetType: DynamoType, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DYN_CAST, dst = dst, srcA = src, typeArg = targetType, line = line))

    fun newObject(dst: Int, className: String? = null, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.NEW_OBJECT,
                dst = dst,
                symbolIndex = if (className != null) addSymbol(className) else -1,
                line = line
            )
        )

    fun newArray(dst: Int, elementRegs: IntArray = IntArray(0), line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.NEW_ARRAY, dst = dst, argRegs = elementRegs, line = line))

    fun newInstance(dst: Int, className: String, argRegs: IntArray = IntArray(0), line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.NEW_INSTANCE,
                dst = dst,
                symbolIndex = addSymbol(className),
                argRegs = argRegs,
                line = line
            )
        )

    fun construct(dst: Int, calleeReg: Int, argRegs: IntArray = IntArray(0), line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CONSTRUCT, dst = dst, srcA = calleeReg, argRegs = argRegs, line = line))

    fun getField(dst: Int, objReg: Int, fieldName: String, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.GET_FIELD, dst = dst, srcA = objReg, symbolIndex = addSymbol(fieldName), line = line))

    fun setField(objReg: Int, fieldName: String, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SET_FIELD, srcA = objReg, srcB = valueReg, symbolIndex = addSymbol(fieldName), line = line))

    fun getPropIc(
        dst: Int,
        objReg: Int,
        propName: String,
        icSlot: Int = allocIcSlot(propName),
        line: Int = -1
    ): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.GET_PROP_IC,
                dst = dst,
                srcA = objReg,
                symbolIndex = addSymbol(propName),
                icSlot = icSlot,
                line = line
            )
        )

    fun setPropIc(
        objReg: Int,
        propName: String,
        valueReg: Int,
        icSlot: Int = allocIcSlot(propName),
        line: Int = -1
    ): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.SET_PROP_IC,
                srcA = objReg,
                srcB = valueReg,
                symbolIndex = addSymbol(propName),
                icSlot = icSlot,
                line = line
            )
        )

    fun getIndex(dst: Int, targetReg: Int, indexReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.GET_INDEX, dst = dst, srcA = targetReg, srcB = indexReg, line = line))

    fun setIndex(targetReg: Int, indexReg: Int, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SET_INDEX, srcA = targetReg, srcB = indexReg, srcC = valueReg, line = line))

    fun deleteProp(dst: Int, objReg: Int, propName: String, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DELETE_PROP, dst = dst, srcA = objReg, symbolIndex = addSymbol(propName), line = line))

    fun deleteIndex(dst: Int, targetReg: Int, indexReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DELETE_INDEX, dst = dst, srcA = targetReg, srcB = indexReg, line = line))

    fun getStatic(dst: Int, ownerAndMember: String, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.GET_STATIC, dst = dst, symbolIndex = addSymbol(ownerAndMember), line = line))

    fun setStatic(ownerAndMember: String, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.SET_STATIC, srcA = valueReg, symbolIndex = addSymbol(ownerAndMember), line = line))

    fun callDirect(dst: Int, functionName: String, argRegs: IntArray = IntArray(0), line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CALL_DIRECT, dst = dst, symbolIndex = addSymbol(functionName), argRegs = argRegs, line = line))

    fun callVirtual(dst: Int, receiverReg: Int, methodName: String, argRegs: IntArray = IntArray(0), line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.CALL_VIRTUAL,
                dst = dst,
                srcA = receiverReg,
                symbolIndex = addSymbol(methodName),
                argRegs = argRegs,
                line = line
            )
        )

    fun callMethodIc(
        dst: Int,
        receiverReg: Int,
        methodName: String,
        argRegs: IntArray = IntArray(0),
        icSlot: Int = allocIcSlot(methodName),
        line: Int = -1
    ): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.CALL_METHOD_IC,
                dst = dst,
                srcA = receiverReg,
                symbolIndex = addSymbol(methodName),
                icSlot = icSlot,
                argRegs = argRegs,
                line = line
            )
        )

    fun callDynamic(
        dst: Int,
        calleeReg: Int,
        argRegs: IntArray = IntArray(0),
        receiverReg: Int = -1,
        line: Int = -1
    ): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.CALL_DYNAMIC,
                dst = dst,
                srcA = calleeReg,
                srcB = receiverReg,
                argRegs = argRegs,
                line = line
            )
        )

    fun makeClosure(dst: Int, functionId: String, captureRegs: IntArray = IntArray(0), line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.MAKE_CLOSURE,
                dst = dst,
                symbolIndex = addSymbol(functionId),
                argRegs = captureRegs,
                line = line
            )
        )

    fun allocCell(dst: Int, initialValueReg: Int = -1, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.ALLOC_CELL, dst = dst, srcA = initialValueReg, line = line))

    fun loadCell(dst: Int, cellReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.LOAD_CELL, dst = dst, srcA = cellReg, line = line))

    fun storeCell(cellReg: Int, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.STORE_CELL, srcA = cellReg, srcB = valueReg, line = line))

    fun loadEnv(dst: Int, name: String, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.LOAD_ENV, dst = dst, symbolIndex = addSymbol(name), line = line))

    fun storeEnv(name: String, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.STORE_ENV, srcA = valueReg, symbolIndex = addSymbol(name), line = line))

    fun defineEnv(name: String, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.DEFINE_ENV, srcA = valueReg, symbolIndex = addSymbol(name), line = line))

    fun jump(targetBlock: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = targetBlock, line = line))

    /** Branch to [trueBlock] when [condReg] is truthy, otherwise branch to [falseBlock]. */
    fun branchIfTrue(condReg: Int, trueBlock: Int, falseBlock: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = condReg, targetBlock = trueBlock, falseBlock = falseBlock, line = line))

    /** Branch to [targetIfFalseBlock] when [condReg] is falsy, otherwise branch to [fallthroughIfTrueBlock]. */
    fun branchIfFalse(condReg: Int, targetIfFalseBlock: Int, fallthroughIfTrueBlock: Int, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.BRANCH_IF_FALSE,
                srcA = condReg,
                targetBlock = targetIfFalseBlock,
                falseBlock = fallthroughIfTrueBlock,
                line = line
            )
        )

    /** Guard that [src] conforms to [targetType], branching to [passBlock] if satisfied or [failBlock] otherwise. */
    fun guardType(src: Int, targetType: DynamoType, passBlock: Int, failBlock: Int, line: Int = -1): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.GUARD_TYPE,
                srcA = src,
                targetBlock = passBlock,
                falseBlock = failBlock,
                typeArg = targetType,
                line = line
            )
        )

    fun switchTable(
        scrutineeReg: Int,
        keys: LongArray,
        targets: IntArray,
        defaultBlock: Int,
        line: Int = -1
    ): DynamoInstruction =
        emit(
            DynamoInstruction(
                DynamoOpcode.SWITCH_TABLE,
                srcA = scrutineeReg,
                targetBlock = defaultBlock,
                switchKeys = keys,
                switchTargets = targets,
                line = line
            )
        )

    fun ret(valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.RETURN, srcA = valueReg, line = line))

    fun retVoid(line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.RETURN_VOID, line = line))

    fun throwEx(exceptionReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.THROW, srcA = exceptionReg, line = line))

    fun catchException(dst: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.CATCH_EXCEPTION, dst = dst, line = line))

    fun yieldValue(dst: Int, valueReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.YIELD, dst = dst, srcA = valueReg, line = line))

    fun awaitValue(dst: Int, promiseReg: Int, line: Int = -1): DynamoInstruction =
        emit(DynamoInstruction(DynamoOpcode.AWAIT, dst = dst, srcA = promiseReg, line = line))

    fun addTryRegion(region: DynamoTryRegion) {
        tryRegions.add(region)
    }

    fun addTryRegion(
        tryStartBlock: Int,
        tryEndBlock: Int,
        catchBlock: Int,
        finallyBlock: Int = -1,
        catchReg: Int = -1,
        catchTypeFqn: String? = null
    ) {
        tryRegions.add(
            DynamoTryRegion(
                tryStartBlock = tryStartBlock,
                tryEndBlock = tryEndBlock,
                catchBlock = catchBlock,
                finallyBlock = finallyBlock,
                catchReg = catchReg,
                catchTypeFqn = catchTypeFqn
            )
        )
    }

    fun addNestedFunction(fn: DynamoFunctionDecl) {
        nestedFunctions.add(fn)
    }

    fun build(): DynamoFunctionDecl = DynamoFunctionDecl(
        id = id,
        name = name,
        params = params.toList(),
        returnType = returnType,
        isAsync = isAsync,
        isGenerator = isGenerator,
        captureNames = captureNames.toList(),
        captureIsByRef = captureIsByRef.copyOf(),
        blocks = blocks.map { DynamoBasicBlock(it.id, it.label, it.instructions.toList()) },
        tryRegions = tryRegions.toList(),
        registerCount = regTypes.size,
        registerTypes = regTypes.toList(),
        constantPool = DynamoConstantPool(
            ints = intPool.toLongArray(),
            doubles = doublePool.toDoubleArray(),
            strings = stringPool.toTypedArray(),
            symbols = symbolPool.toTypedArray(),
            byteBlobs = Array(byteBlobPool.size) { byteBlobPool[it].copyOf() },
            regexDescriptors = regexDescriptorPool.toTypedArray(),
            formatTemplates = formatTemplatePool.toTypedArray(),
            precompiledArtifacts = Array(precompiledArtifactPool.size) {
                val item = precompiledArtifactPool[it]
                item.copy(binaryPayload = item.binaryPayload.copyOf())
            }
        ),
        icSlotNames = icSlotNames.toList(),
        nestedFunctions = nestedFunctions.toList(),
        sourceSpan = sourceSpan,
        visibility = visibility,
        isExported = isExported,
        typeParameters = typeParameters.toList(),
        effects = effects,
        reflection = reflection,
        frameDescriptor = frameDescriptor,
        annotations = annotations.toList(),
        docComment = docComment
    )
}
