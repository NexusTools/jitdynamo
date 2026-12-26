package com.nexustools.jitdynamo.ir

/**
 * Structural verifier ensuring CFG, register, constant-pool, IC-slot, and try-region invariants on Dynamo IR.
 */
open class DynamoIrVerifier {
    open fun verifyModule(module: DynamoModule) {
        for (fn in module.allFunctions()) {
            verify(fn)
        }
    }

    fun verify(fn: DynamoFunctionDecl) {
        if (fn.registerCount < 0) {
            throw DynamoIrVerificationException("registerCount must be >= 0 (was ${fn.registerCount})", fn.id)
        }
        if (fn.registerTypes.size != fn.registerCount) {
            throw DynamoIrVerificationException(
                "registerTypes.size (${fn.registerTypes.size}) != registerCount (${fn.registerCount})",
                fn.id
            )
        }
        if (fn.captureIsByRef.isNotEmpty() && fn.captureIsByRef.size != fn.captureNames.size) {
            throw DynamoIrVerificationException(
                "captureIsByRef.size (${fn.captureIsByRef.size}) != captureNames.size (${fn.captureNames.size})",
                fn.id
            )
        }
        if (fn.blocks.isEmpty()) {
            throw DynamoIrVerificationException("Function must have at least one basic block", fn.id)
        }

        val blockCount = fn.blocks.size
        for (index in fn.blocks.indices) {
            val block = fn.blocks[index]
            if (block.id != index) {
                throw DynamoIrVerificationException(
                    "Block at index $index has non-sequential id ${block.id}",
                    fn.id,
                    block.id
                )
            }
            if (block.instructions.isEmpty()) {
                throw DynamoIrVerificationException("Basic block must not be empty", fn.id, block.id)
            }
            for (i in block.instructions.indices) {
                val instr = block.instructions[i]
                val isLast = i == block.instructions.lastIndex
                if (!isLast && instr.opcode.isTerminator()) {
                    throw DynamoIrVerificationException(
                        "Terminator ${instr.opcode} cannot appear mid-block",
                        fn.id,
                        block.id,
                        i
                    )
                }
                if (isLast && !instr.opcode.isTerminator()) {
                    throw DynamoIrVerificationException(
                        "Basic block must end with a terminator instruction (ended with ${instr.opcode})",
                        fn.id,
                        block.id,
                        i
                    )
                }
                verifyInstruction(fn, block.id, i, instr, blockCount)
            }
        }

        for ((idx, region) in fn.tryRegions.withIndex()) {
            if (region.tryStartBlock !in 0 until blockCount) {
                throw DynamoIrVerificationException(
                    "tryRegions[$idx].tryStartBlock (${region.tryStartBlock}) out of bounds 0 until $blockCount",
                    fn.id
                )
            }
            if (region.tryEndBlock !in region.tryStartBlock until blockCount) {
                throw DynamoIrVerificationException(
                    "tryRegions[$idx].tryEndBlock (${region.tryEndBlock}) out of bounds ${region.tryStartBlock} until $blockCount",
                    fn.id
                )
            }
            if (region.catchBlock !in 0 until blockCount) {
                throw DynamoIrVerificationException(
                    "tryRegions[$idx].catchBlock (${region.catchBlock}) out of bounds 0 until $blockCount",
                    fn.id
                )
            }
            if (region.finallyBlock != -1 && region.finallyBlock !in 0 until blockCount) {
                throw DynamoIrVerificationException(
                    "tryRegions[$idx].finallyBlock (${region.finallyBlock}) out of bounds",
                    fn.id
                )
            }
            if (region.catchReg != -1 && region.catchReg !in 0 until fn.registerCount) {
                throw DynamoIrVerificationException(
                    "tryRegions[$idx].catchReg (${region.catchReg}) out of bounds 0 until ${fn.registerCount}",
                    fn.id
                )
            }
        }

        for (nested in fn.nestedFunctions) {
            verify(nested)
        }
    }

    protected open fun verifyInstruction(
        fn: DynamoFunctionDecl,
        blockId: Int,
        index: Int,
        instr: DynamoInstruction,
        blockCount: Int
    ) {
        verifyRegField(fn, blockId, index, "dst", instr.dst)
        verifyRegField(fn, blockId, index, "srcA", instr.srcA)
        verifyRegField(fn, blockId, index, "srcB", instr.srcB)
        verifyRegField(fn, blockId, index, "srcC", instr.srcC)
        for ((argIdx, reg) in instr.argRegs.withIndex()) {
            if (reg !in 0 until fn.registerCount) {
                throw DynamoIrVerificationException(
                    "argRegs[$argIdx] register $reg out of bounds 0 until ${fn.registerCount}",
                    fn.id,
                    blockId,
                    index
                )
            }
        }

        if (instr.constIndex < -1) {
            throw DynamoIrVerificationException("Invalid negative constIndex ${instr.constIndex}", fn.id, blockId, index)
        }
        if (instr.symbolIndex < -1) {
            throw DynamoIrVerificationException("Invalid negative symbolIndex ${instr.symbolIndex}", fn.id, blockId, index)
        }
        if (instr.icSlot < -1) {
            throw DynamoIrVerificationException("Invalid negative icSlot ${instr.icSlot}", fn.id, blockId, index)
        }

        if (instr.symbolIndex >= 0 && instr.symbolIndex !in fn.constantPool.symbols.indices) {
            throw DynamoIrVerificationException(
                "symbolIndex ${instr.symbolIndex} out of bounds 0 until ${fn.constantPool.symbols.size}",
                fn.id,
                blockId,
                index
            )
        }
        if (instr.icSlot >= 0 && instr.icSlot !in fn.icSlotNames.indices) {
            throw DynamoIrVerificationException(
                "icSlot ${instr.icSlot} out of bounds 0 until ${fn.icSlotNames.size}",
                fn.id,
                blockId,
                index
            )
        }

        when (instr.opcode) {
            DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 -> {
                if (instr.constIndex >= 0 && instr.constIndex !in fn.constantPool.ints.indices) {
                    throw DynamoIrVerificationException(
                        "constIndex ${instr.constIndex} out of bounds for ints (${fn.constantPool.ints.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.CONST_F64 -> {
                if (instr.constIndex >= 0 && instr.constIndex !in fn.constantPool.doubles.indices) {
                    throw DynamoIrVerificationException(
                        "constIndex ${instr.constIndex} out of bounds for doubles (${fn.constantPool.doubles.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.CONST_STR -> {
                if (instr.constIndex !in fn.constantPool.strings.indices) {
                    throw DynamoIrVerificationException(
                        "CONST_STR constIndex ${instr.constIndex} out of bounds for strings (${fn.constantPool.strings.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.CONST_BYTES -> {
                if (instr.constIndex !in fn.constantPool.byteBlobs.indices) {
                    throw DynamoIrVerificationException(
                        "CONST_BYTES constIndex ${instr.constIndex} out of bounds for byteBlobs (${fn.constantPool.byteBlobs.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                requireReg(fn, blockId, index, "dst", instr.dst)
            }
            DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                if (instr.constIndex !in fn.constantPool.regexDescriptors.indices) {
                    throw DynamoIrVerificationException(
                        "LOAD_PRECOMPILED_REGEX constIndex ${instr.constIndex} out of bounds for regexDescriptors (${fn.constantPool.regexDescriptors.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                requireReg(fn, blockId, index, "dst", instr.dst)
            }
            DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                if (instr.constIndex !in fn.constantPool.formatTemplates.indices) {
                    throw DynamoIrVerificationException(
                        "LOAD_FORMAT_TEMPLATE constIndex ${instr.constIndex} out of bounds for formatTemplates (${fn.constantPool.formatTemplates.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                requireReg(fn, blockId, index, "dst", instr.dst)
            }
            DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                if (instr.constIndex !in fn.constantPool.precompiledArtifacts.indices) {
                    throw DynamoIrVerificationException(
                        "LOAD_PRECOMPILED_OBJECT constIndex ${instr.constIndex} out of bounds for precompiledArtifacts (${fn.constantPool.precompiledArtifacts.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                requireReg(fn, blockId, index, "dst", instr.dst)
            }
            DynamoOpcode.STR_CONCAT_N -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
            }
            DynamoOpcode.GET_PROP_IC, DynamoOpcode.SET_PROP_IC, DynamoOpcode.CALL_METHOD_IC -> {
                if (instr.icSlot !in fn.icSlotNames.indices) {
                    throw DynamoIrVerificationException(
                        "${instr.opcode} requires valid icSlot (was ${instr.icSlot})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                if (instr.symbolIndex !in fn.constantPool.symbols.indices) {
                    throw DynamoIrVerificationException(
                        "${instr.opcode} requires valid symbolIndex (was ${instr.symbolIndex})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.GET_FIELD,
            DynamoOpcode.SET_FIELD,
            DynamoOpcode.DELETE_PROP,
            DynamoOpcode.GET_STATIC,
            DynamoOpcode.SET_STATIC,
            DynamoOpcode.CALL_DIRECT,
            DynamoOpcode.CALL_VIRTUAL,
            DynamoOpcode.MAKE_CLOSURE,
            DynamoOpcode.LOAD_ENV,
            DynamoOpcode.STORE_ENV,
            DynamoOpcode.DEFINE_ENV,
            DynamoOpcode.NEW_INSTANCE -> {
                if (instr.symbolIndex !in fn.constantPool.symbols.indices) {
                    throw DynamoIrVerificationException(
                        "${instr.opcode} requires valid symbolIndex (was ${instr.symbolIndex})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.JUMP -> {
                if (instr.targetBlock !in 0 until blockCount) {
                    throw DynamoIrVerificationException(
                        "JUMP targetBlock ${instr.targetBlock} out of bounds 0 until $blockCount",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                requireReg(fn, blockId, index, "srcA", instr.srcA)
                if (instr.targetBlock !in 0 until blockCount) {
                    throw DynamoIrVerificationException(
                        "${instr.opcode} targetBlock ${instr.targetBlock} out of bounds 0 until $blockCount",
                        fn.id,
                        blockId,
                        index
                    )
                }
                if (instr.falseBlock !in 0 until blockCount) {
                    throw DynamoIrVerificationException(
                        "${instr.opcode} falseBlock ${instr.falseBlock} out of bounds 0 until $blockCount",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.GUARD_TYPE -> {
                requireReg(fn, blockId, index, "srcA", instr.srcA)
                if (instr.targetBlock !in 0 until blockCount) {
                    throw DynamoIrVerificationException(
                        "GUARD_TYPE targetBlock ${instr.targetBlock} out of bounds 0 until $blockCount",
                        fn.id,
                        blockId,
                        index
                    )
                }
                if (instr.falseBlock !in 0 until blockCount) {
                    throw DynamoIrVerificationException(
                        "GUARD_TYPE falseBlock ${instr.falseBlock} out of bounds 0 until $blockCount",
                        fn.id,
                        blockId,
                        index
                    )
                }
                if (instr.typeArg == null) {
                    throw DynamoIrVerificationException(
                        "GUARD_TYPE requires non-null typeArg",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.SWITCH_TABLE -> {
                requireReg(fn, blockId, index, "srcA", instr.srcA)
                if (instr.targetBlock !in 0 until blockCount) {
                    throw DynamoIrVerificationException(
                        "SWITCH_TABLE default targetBlock ${instr.targetBlock} out of bounds 0 until $blockCount",
                        fn.id,
                        blockId,
                        index
                    )
                }
                if (instr.switchKeys.size != instr.switchTargets.size) {
                    throw DynamoIrVerificationException(
                        "SWITCH_TABLE switchKeys.size (${instr.switchKeys.size}) != switchTargets.size (${instr.switchTargets.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                for ((caseIdx, target) in instr.switchTargets.withIndex()) {
                    if (target !in 0 until blockCount) {
                        throw DynamoIrVerificationException(
                            "SWITCH_TABLE switchTargets[$caseIdx] ($target) out of bounds 0 until $blockCount",
                            fn.id,
                            blockId,
                            index
                        )
                    }
                }
            }
            DynamoOpcode.RETURN, DynamoOpcode.THROW -> {
                requireReg(fn, blockId, index, "srcA", instr.srcA)
            }
            DynamoOpcode.MOVE -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
                requireReg(fn, blockId, index, "srcA", instr.srcA)
            }
            DynamoOpcode.LOAD_PARAM -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
                if (instr.immLong < 0L) {
                    throw DynamoIrVerificationException(
                        "LOAD_PARAM immLong parameter index must be >= 0 (was ${instr.immLong})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.ADD_I32,
            DynamoOpcode.SUB_I32,
            DynamoOpcode.MUL_I32,
            DynamoOpcode.DIV_I32,
            DynamoOpcode.REM_I32,
            DynamoOpcode.AND_I32,
            DynamoOpcode.OR_I32,
            DynamoOpcode.XOR_I32,
            DynamoOpcode.SHL_I32,
            DynamoOpcode.SHR_I32,
            DynamoOpcode.USHR_I32,
            DynamoOpcode.CMP_I32,
            DynamoOpcode.UDIV_I32,
            DynamoOpcode.UREM_I32,
            DynamoOpcode.UDIV_I64,
            DynamoOpcode.UREM_I64,
            DynamoOpcode.CMP_U32,
            DynamoOpcode.CMP_U64,
            DynamoOpcode.MIN_F64,
            DynamoOpcode.MAX_F64,
            DynamoOpcode.COPYSIGN_F64,
            DynamoOpcode.POW_F64,
            DynamoOpcode.ATAN2_F64,
            DynamoOpcode.HYPOT_F64 -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
                requireReg(fn, blockId, index, "srcA", instr.srcA)
                requireReg(fn, blockId, index, "srcB", instr.srcB)
            }
            DynamoOpcode.NEG_I32,
            DynamoOpcode.CONV_I32_F64,
            DynamoOpcode.CONV_F64_I32,
            DynamoOpcode.F64_TO_BITS_I64,
            DynamoOpcode.I64_BITS_TO_F64,
            DynamoOpcode.F64_TO_F32,
            DynamoOpcode.F32_TO_F64,
            DynamoOpcode.SQRT_F64,
            DynamoOpcode.ABS_F64,
            DynamoOpcode.FLOOR_F64,
            DynamoOpcode.CEIL_F64,
            DynamoOpcode.TRUNC_F64,
            DynamoOpcode.EXP_F64,
            DynamoOpcode.EXPM1_F64,
            DynamoOpcode.LOG_F64,
            DynamoOpcode.LOG1P_F64,
            DynamoOpcode.SIN_F64,
            DynamoOpcode.COS_F64,
            DynamoOpcode.TANH_F64,
            DynamoOpcode.SINH_F64,
            DynamoOpcode.COSH_F64,
            DynamoOpcode.ERF_F64 -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
                requireReg(fn, blockId, index, "srcA", instr.srcA)
            }
            DynamoOpcode.SELECT_I32,
            DynamoOpcode.SELECT_I64,
            DynamoOpcode.SELECT_F64,
            DynamoOpcode.FMA_F64 -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
                requireReg(fn, blockId, index, "srcA", instr.srcA)
                requireReg(fn, blockId, index, "srcB", instr.srcB)
                requireReg(fn, blockId, index, "srcC", instr.srcC)
            }
            DynamoOpcode.MEM_LOAD_F64,
            DynamoOpcode.MEM_LOAD_I32,
            DynamoOpcode.MEM_LOAD_I64,
            DynamoOpcode.MEM_LOAD_U8,
            DynamoOpcode.MEM_LOAD_I8,
            DynamoOpcode.MEM_LOAD_I16,
            DynamoOpcode.MEM_LOAD_U16,
            DynamoOpcode.MEM_LOAD_F32,
            DynamoOpcode.MEM_GROW -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
                requireReg(fn, blockId, index, "srcB", instr.srcB)
            }
            DynamoOpcode.MEM_STORE_F64,
            DynamoOpcode.MEM_STORE_I32,
            DynamoOpcode.MEM_STORE_I64,
            DynamoOpcode.MEM_STORE_U8,
            DynamoOpcode.MEM_STORE_I16,
            DynamoOpcode.MEM_STORE_F32 -> {
                requireReg(fn, blockId, index, "srcB", instr.srcB)
                requireReg(fn, blockId, index, "srcC", instr.srcC)
            }
            DynamoOpcode.CALL_INDIRECT_TABLE -> {
                requireReg(fn, blockId, index, "srcA", instr.srcA)
                if (instr.symbolIndex !in fn.constantPool.symbols.indices) {
                    throw DynamoIrVerificationException(
                        "CALL_INDIRECT_TABLE requires valid symbolIndex (was ${instr.symbolIndex})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.MEM_COPY -> {
                requireReg(fn, blockId, index, "srcC", instr.srcC)
                if (instr.argRegs.isEmpty()) {
                    requireReg(fn, blockId, index, "srcA", instr.srcA)
                    requireReg(fn, blockId, index, "srcB", instr.srcB)
                } else if (instr.argRegs.size < 2) {
                    throw DynamoIrVerificationException(
                        "MEM_COPY with argRegs requires [dstOffset, srcOffset] (size was ${instr.argRegs.size})",
                        fn.id,
                        blockId,
                        index
                    )
                }
            }
            DynamoOpcode.MEM_FILL -> {
                requireReg(fn, blockId, index, "srcB", instr.srcB)
                requireReg(fn, blockId, index, "srcC", instr.srcC)
            }
            DynamoOpcode.MEM_LEN -> {
                requireReg(fn, blockId, index, "dst", instr.dst)
            }
            DynamoOpcode.HOST_SYSCALL -> {
                if (instr.symbolIndex !in fn.constantPool.symbols.indices) {
                    throw DynamoIrVerificationException(
                        "HOST_SYSCALL requires valid symbolIndex (was ${instr.symbolIndex})",
                        fn.id,
                        blockId,
                        index
                    )
                }
                if (instr.immBool) {
                    requireReg(fn, blockId, index, "srcA", instr.srcA)
                    requireReg(fn, blockId, index, "srcB", instr.srcB)
                    requireReg(fn, blockId, index, "srcC", instr.srcC)
                    if (instr.argRegs.size != 1) {
                        throw DynamoIrVerificationException(
                            "HOST_SYSCALL arena mode (immBool=true) requires argRegs.size == 1 (was ${instr.argRegs.size})",
                            fn.id,
                            blockId,
                            index
                        )
                    }
                }
            }
            else -> Unit
        }
    }

    protected fun verifyRegField(fn: DynamoFunctionDecl, blockId: Int, index: Int, field: String, reg: Int) {
        if (reg < -1 || reg >= fn.registerCount) {
            throw DynamoIrVerificationException(
                "$field register $reg out of bounds 0 until ${fn.registerCount}",
                fn.id,
                blockId,
                index
            )
        }
    }

    protected fun requireReg(fn: DynamoFunctionDecl, blockId: Int, index: Int, field: String, reg: Int) {
        if (reg !in 0 until fn.registerCount) {
            throw DynamoIrVerificationException(
                "$field register required in 0 until ${fn.registerCount} (was $reg)",
                fn.id,
                blockId,
                index
            )
        }
    }
}
