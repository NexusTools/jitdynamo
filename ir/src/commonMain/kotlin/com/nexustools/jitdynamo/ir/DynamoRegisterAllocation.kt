package com.nexustools.jitdynamo.ir

/**
 * Physical register and spill-slot assignment produced by [DynamoLinearScanAllocator].
 */
data class DynamoRegisterAllocation(
    val virtualToPhysical: Map<Int, Int>,
    val virtualToSpillSlot: Map<Int, Int>,
    val registerClasses: Map<Int, DynamoRegisterClass>,
    val intervals: List<DynamoLiveInterval>,
    val intGprCount: Int,
    val fpRegCount: Int,
    val objRefCount: Int,
    val spillSlotCount: Int
) {
    val totalFrameSlots: Int
        get() = intGprCount + fpRegCount + objRefCount + spillSlotCount

    fun isSpilled(virtualReg: Int): Boolean = virtualReg in virtualToSpillSlot

    fun physicalRegisterOrNull(virtualReg: Int): Int? = virtualToPhysical[virtualReg]

    fun spillSlotOrNull(virtualReg: Int): Int? = virtualToSpillSlot[virtualReg]
}
