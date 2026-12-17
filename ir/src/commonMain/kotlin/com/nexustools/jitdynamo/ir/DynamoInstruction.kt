package com.nexustools.jitdynamo.ir

/**
 * Single IR instruction operating on typed/dynamic virtual registers inside a [DynamoBasicBlock].
 */
data class DynamoInstruction(
    val opcode: DynamoOpcode,
    val dst: Int = -1,
    val srcA: Int = -1,
    val srcB: Int = -1,
    val srcC: Int = -1,
    val constIndex: Int = -1,
    val symbolIndex: Int = -1,
    val immLong: Long = 0L,
    val immDouble: Double = 0.0,
    val immBool: Boolean = false,
    val icSlot: Int = -1,
    val targetBlock: Int = -1,
    val falseBlock: Int = -1,
    val predicate: DynamoCmpPredicate = DynamoCmpPredicate.EQ,
    val switchKeys: LongArray = EMPTY_LONG_ARRAY,
    val switchTargets: IntArray = EMPTY_INT_ARRAY,
    val argRegs: IntArray = EMPTY_INT_ARRAY,
    val typeArg: DynamoType? = null,
    val line: Int = -1
) {
    inline fun forEachReadReg(action: (Int) -> Unit) {
        if (srcA >= 0) action(srcA)
        if (srcB >= 0) action(srcB)
        if (srcC >= 0) action(srcC)
        for (reg in argRegs) {
            if (reg >= 0) action(reg)
        }
    }

    inline fun forEachSuccessor(action: (Int) -> Unit) {
        when (opcode) {
            DynamoOpcode.JUMP -> if (targetBlock >= 0) action(targetBlock)
            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE, DynamoOpcode.GUARD_TYPE -> {
                if (targetBlock >= 0) action(targetBlock)
                if (falseBlock >= 0) action(falseBlock)
            }
            DynamoOpcode.SWITCH_TABLE -> {
                for (t in switchTargets) {
                    if (t >= 0) action(t)
                }
                if (targetBlock >= 0) action(targetBlock)
            }
            else -> Unit
        }
    }

    fun readRegisters(): List<Int> {
        if (srcA < 0 && srcB < 0 && srcC < 0 && argRegs.isEmpty()) return emptyList()
        return buildList { forEachReadReg { add(it) } }
    }

    fun writtenRegisters(): List<Int> = if (dst >= 0) listOf(dst) else emptyList()

    fun successorBlocks(): List<Int> = when (opcode) {
        DynamoOpcode.JUMP -> if (targetBlock >= 0) listOf(targetBlock) else emptyList()
        DynamoOpcode.BRANCH_IF_TRUE,
        DynamoOpcode.BRANCH_IF_FALSE,
        DynamoOpcode.GUARD_TYPE,
        DynamoOpcode.SWITCH_TABLE -> buildList { forEachSuccessor { add(it) } }
        else -> emptyList()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DynamoInstruction) return false
        return opcode == other.opcode &&
            dst == other.dst &&
            srcA == other.srcA &&
            srcB == other.srcB &&
            srcC == other.srcC &&
            constIndex == other.constIndex &&
            symbolIndex == other.symbolIndex &&
            immLong == other.immLong &&
            immDouble.toRawBits() == other.immDouble.toRawBits() &&
            immBool == other.immBool &&
            icSlot == other.icSlot &&
            targetBlock == other.targetBlock &&
            falseBlock == other.falseBlock &&
            predicate == other.predicate &&
            switchKeys.contentEquals(other.switchKeys) &&
            switchTargets.contentEquals(other.switchTargets) &&
            argRegs.contentEquals(other.argRegs) &&
            typeArg == other.typeArg &&
            line == other.line
    }

    override fun hashCode(): Int {
        var result = opcode.hashCode()
        result = 31 * result + dst
        result = 31 * result + srcA
        result = 31 * result + srcB
        result = 31 * result + srcC
        result = 31 * result + constIndex
        result = 31 * result + symbolIndex
        result = 31 * result + immLong.hashCode()
        result = 31 * result + immDouble.toRawBits().hashCode()
        result = 31 * result + immBool.hashCode()
        result = 31 * result + icSlot
        result = 31 * result + targetBlock
        result = 31 * result + falseBlock
        result = 31 * result + predicate.hashCode()
        result = 31 * result + switchKeys.contentHashCode()
        result = 31 * result + switchTargets.contentHashCode()
        result = 31 * result + argRegs.contentHashCode()
        result = 31 * result + (typeArg?.hashCode() ?: 0)
        result = 31 * result + line
        return result
    }

    companion object {
        val EMPTY_LONG_ARRAY: LongArray = LongArray(0)
        val EMPTY_INT_ARRAY: IntArray = IntArray(0)
    }
}
