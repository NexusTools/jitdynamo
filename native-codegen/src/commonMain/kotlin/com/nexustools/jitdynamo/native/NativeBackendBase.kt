package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoLiveInterval
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoRegisterAllocation
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Shared frame/metadata/liveness analysis and lowering helpers inherited by all architecture
 * backends inside `:native-codegen`.
 */
internal abstract class NativeBackendBase(
    protected val fn: DynamoFunctionDecl,
    protected val allocation: DynamoRegisterAllocation,
    intervals: List<DynamoLiveInterval>,
    protected val typePoolMap: Map<DynamoType, Int>,
    protected val paramSlotTypes: Array<DynamoType>,
    protected val frameSlotMap: IntArray,
    protected val frameRegSlotCount: Int,
    protected val moduleContext: NativeModuleCompileContext?,
    protected val pcTable: MutableList<NativePcFrameEntry>
) {
    sealed class ArgValue {
        data class Imm(val value: Long) : ArgValue()
        data class Imm64(val value: Long) : ArgValue()
        data object FramePtr : ArgValue()
    }

    protected val blockStart = IntArray(fn.blocks.size)
    protected val tryCatchBlocks: Set<Int> = fn.tryRegions.mapTo(LinkedHashSet()) { it.catchBlock }
    protected val finallyBlocks: Set<Int> = fn.tryRegions.mapNotNullTo(LinkedHashSet()) {
        if (it.finallyBlock >= 0) it.finallyBlock else null
    }
    protected val hasFinallyRegions: Boolean = finallyBlocks.isNotEmpty()
    protected val regionsByBlock: Array<List<Int>>
    protected val finallyDispatchTargetsByBlock: Array<List<Int>>
    protected val sortedIntervals = intervals
    protected val hasAnyObjRefReg: Boolean
    protected val hasAnyTrampolineOrCall: Boolean
    protected val mayInternHandles: Boolean
    protected val maxDirectCalleeArgsBytes: Int
    protected val maxDirectCalleeFrameBytes: Int

    init {
        var cursor = 0
        for (b in fn.blocks.indices) {
            blockStart[b] = cursor
            cursor += fn.blocks[b].instructions.size
        }
        val sortedRegions = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
        regionsByBlock = Array(fn.blocks.size) { b ->
            val list = ArrayList<Int>()
            for (r in sortedRegions) {
                if (b in r.tryStartBlock..r.tryEndBlock && r.catchBlock !in list) {
                    list.add(r.catchBlock)
                }
                if (r.finallyBlock >= 0 &&
                    (b in r.tryStartBlock..r.tryEndBlock || b == r.catchBlock) &&
                    r.finallyBlock !in list
                ) {
                    list.add(r.finallyBlock)
                }
            }
            list
        }

        finallyDispatchTargetsByBlock = Array(fn.blocks.size) { _ ->
            if (!hasFinallyRegions) {
                emptyList()
            } else {
                val targets = LinkedHashSet<Int>()
                for (r in sortedRegions) {
                    if (r.finallyBlock >= 0) targets.add(r.finallyBlock)
                    if (r.catchBlock >= 0) targets.add(r.catchBlock)
                }
                for (blk in fn.blocks) {
                    for (ins in blk.instructions) {
                        for (succ in ins.successorBlocks()) {
                            targets.add(succ)
                        }
                    }
                }
                targets.toList().sorted()
            }
        }

        var anyObj = false
        for (r in 0 until fn.registerCount) {
            if (DynamoRegisterClass.fromType(fn.registerTypes[r]) == DynamoRegisterClass.OBJ_REF) {
                anyObj = true
                break
            }
        }
        hasAnyObjRefReg = anyObj

        var anyCall = false
        var anyInterning = fn.tryRegions.isNotEmpty()
        var maxCalleeArgs = 0
        var maxCalleeFrame = 0
        for (blk in fn.blocks) {
            for (ins in blk.instructions) {
                if (!ins.opcode.isPure() ||
                    DirectLibmTable.tableIndexOrNull(ins.opcode) != null ||
                    ins.opcode == DynamoOpcode.STR_CONCAT_N ||
                    ins.opcode == DynamoOpcode.CONST_STR || ins.opcode == DynamoOpcode.CONST_BYTES ||
                    ins.opcode == DynamoOpcode.LOAD_PRECOMPILED_REGEX ||
                    ins.opcode == DynamoOpcode.LOAD_FORMAT_TEMPLATE ||
                    ins.opcode == DynamoOpcode.LOAD_PRECOMPILED_OBJECT
                ) {
                    anyCall = true
                }
                if (opcodeMayInternHandles(ins)) {
                    anyInterning = true
                }
                if (ins.opcode == DynamoOpcode.CALL_DIRECT && moduleContext != null) {
                    val sym = fn.constantPool.symbols.getOrNull(ins.symbolIndex)
                    val callee = if (sym != null) moduleContext.resolveDirectCallee(sym) else null
                    if (callee != null) {
                        val argSlots = maxOf(callee.paramSlotTypes.size, ins.argRegs.size, 1)
                        val argsBytes = alignUp16(argSlots * 8)
                        if (argsBytes > maxCalleeArgs) maxCalleeArgs = argsBytes
                        val frameSlots = NativeFrameLayout.HEADER_SLOT_COUNT +
                            callee.frameRegSlotCount + callee.maxArgStagingSlots
                        val frameBytes = alignUp16(frameSlots * 8)
                        if (frameBytes > maxCalleeFrame) maxCalleeFrame = frameBytes
                    }
                }
            }
        }
        hasAnyTrampolineOrCall = anyCall
        mayInternHandles = anyInterning
        maxDirectCalleeArgsBytes = maxCalleeArgs
        maxDirectCalleeFrameBytes = maxCalleeFrame
    }

    private fun opcodeMayInternHandles(ins: DynamoInstruction): Boolean {
        if (ins.dst >= 0 && DynamoRegisterClass.fromType(fn.registerTypes[ins.dst]) == DynamoRegisterClass.OBJ_REF) {
            return true
        }
        return when (ins.opcode) {
            DynamoOpcode.BOX,
            DynamoOpcode.UNBOX,
            DynamoOpcode.CONST_STR,
            DynamoOpcode.CONST_BYTES,
            DynamoOpcode.LOAD_PRECOMPILED_REGEX,
            DynamoOpcode.LOAD_FORMAT_TEMPLATE,
            DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
            DynamoOpcode.STR_CONCAT_N,
            DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
            DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW,
            DynamoOpcode.DYN_CONCAT, DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR,
            DynamoOpcode.DYN_BIT_XOR, DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR,
            DynamoOpcode.DYN_USHR, DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE,
            DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
            DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT,
            DynamoOpcode.DYN_GE, DynamoOpcode.DYN_SPACESHIP,
            DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS, DynamoOpcode.DYN_BIT_NOT,
            DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_TYPEOF,
            DynamoOpcode.DYN_INSTANCEOF, DynamoOpcode.DYN_CAST,
            DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_ARRAY, DynamoOpcode.NEW_INSTANCE,
            DynamoOpcode.CONSTRUCT, DynamoOpcode.GET_FIELD, DynamoOpcode.SET_FIELD,
            DynamoOpcode.DELETE_PROP, DynamoOpcode.GET_PROP_IC, DynamoOpcode.SET_PROP_IC,
            DynamoOpcode.GET_INDEX, DynamoOpcode.SET_INDEX, DynamoOpcode.DELETE_INDEX,
            DynamoOpcode.GET_STATIC, DynamoOpcode.SET_STATIC,
            DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC, DynamoOpcode.CALL_DYNAMIC,
            DynamoOpcode.MAKE_CLOSURE, DynamoOpcode.ALLOC_CELL, DynamoOpcode.LOAD_CELL,
            DynamoOpcode.STORE_CELL, DynamoOpcode.LOAD_ENV, DynamoOpcode.STORE_ENV,
            DynamoOpcode.DEFINE_ENV, DynamoOpcode.THROW, DynamoOpcode.CATCH_EXCEPTION,
            DynamoOpcode.AWAIT, DynamoOpcode.GUARD_TYPE -> true
            DynamoOpcode.CALL_DIRECT -> {
                val callee = resolveDirectCallee(ins)
                callee == null || !callee.isLeafNoThrowNoAlloc
            }
            else -> false
        }
    }

    protected fun alignUp16(bytes: Int): Int = ((bytes + 15) / 16) * 16

    protected fun alignUp8(bytes: Int): Int = ((bytes + 7) / 8) * 8

    protected fun frameSlotOf(vReg: Int): Int = frameSlotMap[vReg]

    protected fun frameSlotOffset(vReg: Int): Int =
        NativeFrameLayout.registerSlotOffsetBytes(frameSlotMap[vReg])

    protected fun argStagingOffset(argIndex: Int): Int =
        NativeFrameLayout.argStagingSlotOffsetBytes(frameRegSlotCount, argIndex)

    protected fun resolveDirectCallee(instr: DynamoInstruction): NativeModuleCompileContext.CalleeDescriptor? {
        val ctx = moduleContext ?: return null
        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: return null
        return ctx.resolveDirectCallee(sym)
    }

    protected fun resolveKnownTypeId(typeName: String?): Int {
        val ctx = moduleContext ?: return -1
        return ctx.classHierarchy.resolveTypeId(typeName) ?: -1
    }

    protected fun resolveGuardTypeId(type: DynamoType): Int = when (type) {
        is DynamoType.Ref -> resolveKnownTypeId(type.fqn)
        is DynamoType.GenericRef -> resolveKnownTypeId(type.fqn)
        else -> -1
    }

    protected fun needsFinallyCheckOnBranch(fromBlock: Int, nextBlock: Int): Boolean {
        if (!hasFinallyRegions) return false
        if (fromBlock in finallyBlocks) return true
        for (r in fn.tryRegions) {
            if (r.finallyBlock < 0) continue
            val inTry = fromBlock in r.tryStartBlock..r.tryEndBlock
            val inCatch = fromBlock == r.catchBlock && r.catchBlock != r.finallyBlock
            if (inTry) {
                if (nextBlock !in r.tryStartBlock..r.tryEndBlock &&
                    nextBlock != r.finallyBlock &&
                    nextBlock != r.catchBlock
                ) {
                    return true
                }
            } else if (inCatch) {
                if (nextBlock != r.finallyBlock && nextBlock != r.catchBlock) {
                    return true
                }
            }
        }
        return false
    }

    protected fun needsFinallyCheckOnReturn(fromBlock: Int): Boolean {
        if (!hasFinallyRegions) return false
        if (fromBlock in finallyBlocks) return true
        for (r in fn.tryRegions) {
            if (r.finallyBlock < 0) continue
            if (fromBlock in r.tryStartBlock..r.tryEndBlock || fromBlock == r.catchBlock) {
                return true
            }
        }
        return false
    }

    protected fun liveAllocatedRegsAt(pos: Int): List<Int> {
        val out = ArrayList<Int>()
        for (interval in sortedIntervals) {
            if (interval.startPos <= pos && pos <= interval.endPos) {
                val reg = interval.virtualReg
                if (reg in allocation.virtualToPhysical && isAllocatableClass(reg)) {
                    out.add(reg)
                }
            }
        }
        return out
    }

    protected open fun isAllocatableClass(vReg: Int): Boolean {
        val cls = DynamoRegisterClass.fromType(fn.registerTypes[vReg])
        return cls == DynamoRegisterClass.INT_GPR || cls == DynamoRegisterClass.FP_REG
    }

    protected fun isIntClass(vReg: Int): Boolean =
        DynamoRegisterClass.fromType(fn.registerTypes[vReg]) == DynamoRegisterClass.INT_GPR

    protected fun isFpClass(vReg: Int): Boolean =
        DynamoRegisterClass.fromType(fn.registerTypes[vReg]) == DynamoRegisterClass.FP_REG

    protected fun isObjClass(vReg: Int): Boolean =
        DynamoRegisterClass.fromType(fn.registerTypes[vReg]) == DynamoRegisterClass.OBJ_REF

    protected fun resolveIntConst(instr: DynamoInstruction): Long =
        if (instr.constIndex >= 0) fn.constantPool.ints[instr.constIndex] else instr.immLong

    protected fun resolveDoubleConst(instr: DynamoInstruction): Double =
        if (instr.constIndex >= 0) fn.constantPool.doubles[instr.constIndex] else instr.immDouble

    protected fun encodeBoxKind(type: DynamoType?): Int = when (type) {
        null -> NativeFrameLayout.BOX_KIND_NONE
        DynamoType.Bool -> NativeFrameLayout.BOX_KIND_BOOL
        DynamoType.I8 -> NativeFrameLayout.BOX_KIND_I8
        DynamoType.U8 -> NativeFrameLayout.BOX_KIND_U8
        DynamoType.I16 -> NativeFrameLayout.BOX_KIND_I16
        DynamoType.I32 -> NativeFrameLayout.BOX_KIND_I32
        DynamoType.I64 -> NativeFrameLayout.BOX_KIND_I64
        DynamoType.F32 -> NativeFrameLayout.BOX_KIND_F32
        DynamoType.F64 -> NativeFrameLayout.BOX_KIND_F64
        else -> NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE + typePoolMap.getValue(type)
    }

    protected fun returnKindForType(type: DynamoType): Long = when (type) {
        DynamoType.Void -> NativeFrameLayout.RETURN_VOID
        DynamoType.Bool -> NativeFrameLayout.RETURN_BOOL
        DynamoType.I8 -> NativeFrameLayout.RETURN_I8
        DynamoType.U8 -> NativeFrameLayout.RETURN_U8
        DynamoType.I16 -> NativeFrameLayout.RETURN_I16
        DynamoType.I32 -> NativeFrameLayout.RETURN_I32
        DynamoType.I64 -> NativeFrameLayout.RETURN_I64
        DynamoType.F32 -> NativeFrameLayout.RETURN_F32
        DynamoType.F64 -> NativeFrameLayout.RETURN_F64
        else -> NativeFrameLayout.RETURN_OBJ_HANDLE
    }

    protected fun recordPcEntry(pcOffset: Int, blockId: Int, line: Int) {
        pcTable.add(
            NativePcFrameEntry(
                pcOffset = pcOffset,
                blockId = blockId,
                line = line,
                descriptor = fn.frameDescriptor
            )
        )
    }
}
