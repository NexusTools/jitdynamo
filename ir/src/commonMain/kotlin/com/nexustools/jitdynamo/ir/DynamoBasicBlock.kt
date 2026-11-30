package com.nexustools.jitdynamo.ir

/**
 * Single basic block ending in a terminator instruction.
 */
data class DynamoBasicBlock(
    val id: Int,
    val label: String = "bb$id",
    val instructions: List<DynamoInstruction>
) {
    fun terminatorOrNull(): DynamoInstruction? = instructions.lastOrNull()

    fun successorIds(): List<Int> = terminatorOrNull()?.successorBlocks() ?: emptyList()
}
