package com.nexustools.jitdynamo.ir

/**
 * Contiguous linear instruction-position live range `[startPos, endPos]` for a virtual register.
 */
data class DynamoLiveInterval(
    val virtualReg: Int,
    val registerClass: DynamoRegisterClass,
    val startPos: Int,
    val endPos: Int
) : Comparable<DynamoLiveInterval> {
    override fun compareTo(other: DynamoLiveInterval): Int {
        val startCmp = startPos.compareTo(other.startPos)
        if (startCmp != 0) return startCmp
        val endCmp = endPos.compareTo(other.endPos)
        if (endCmp != 0) return endCmp
        return virtualReg.compareTo(other.virtualReg)
    }
}
