package com.nexustools.jitdynamo.ir

/**
 * Poletto-Sarkar linear scan register allocator operating independently per [DynamoRegisterClass].
 */
class DynamoLinearScanAllocator(
    val maxIntGprs: Int = 12,
    val maxFpRegs: Int = 14,
    val maxObjRefs: Int = 12
) {
    init {
        require(maxIntGprs >= 0) { "maxIntGprs must be >= 0" }
        require(maxFpRegs >= 0) { "maxFpRegs must be >= 0" }
        require(maxObjRefs >= 0) { "maxObjRefs must be >= 0" }
    }

    fun allocate(
        fn: DynamoFunctionDecl,
        intervals: List<DynamoLiveInterval> = DynamoLivenessAnalyzer().analyze(fn)
    ): DynamoRegisterAllocation {
        val virtualToPhysical = LinkedHashMap<Int, Int>()
        val virtualToSpillSlot = LinkedHashMap<Int, Int>()
        val registerClasses = LinkedHashMap<Int, DynamoRegisterClass>()
        for (r in 0 until fn.registerCount) {
            registerClasses[r] = DynamoRegisterClass.fromType(fn.registerTypes[r])
        }

        var nextSpillSlot = 0

        fun allocateClass(regClass: DynamoRegisterClass, maxPhysical: Int): Int {
            val classIntervals = intervals.filter { it.registerClass == regClass }.sorted()
            val active = ArrayList<DynamoLiveInterval>()
            val freeRegs = ArrayList<Int>(maxPhysical)
            for (p in 0 until maxPhysical) freeRegs.add(p)
            var maxUsedPlusOne = 0

            fun insertActiveSorted(interval: DynamoLiveInterval) {
                var idx = 0
                while (idx < active.size && active[idx].endPos <= interval.endPos) {
                    idx++
                }
                active.add(idx, interval)
            }

            fun returnFreeRegSorted(reg: Int) {
                var idx = 0
                while (idx < freeRegs.size && freeRegs[idx] < reg) {
                    idx++
                }
                freeRegs.add(idx, reg)
            }

            for (current in classIntervals) {
                // Expire intervals that ended strictly before current.startPos.
                val iter = active.iterator()
                while (iter.hasNext()) {
                    val old = iter.next()
                    if (old.endPos < current.startPos) {
                        iter.remove()
                        val freedReg = virtualToPhysical[old.virtualReg]
                        if (freedReg != null) {
                            returnFreeRegSorted(freedReg)
                        }
                    } else {
                        break
                    }
                }

                if (freeRegs.isNotEmpty()) {
                    val phys = freeRegs.removeAt(0)
                    virtualToPhysical[current.virtualReg] = phys
                    if (phys + 1 > maxUsedPlusOne) maxUsedPlusOne = phys + 1
                    insertActiveSorted(current)
                } else if (active.isNotEmpty() && active.last().endPos > current.endPos) {
                    val spill = active.removeAt(active.lastIndex)
                    val stolenReg = virtualToPhysical.remove(spill.virtualReg)!!
                    virtualToSpillSlot[spill.virtualReg] = nextSpillSlot++
                    virtualToPhysical[current.virtualReg] = stolenReg
                    insertActiveSorted(current)
                } else {
                    virtualToSpillSlot[current.virtualReg] = nextSpillSlot++
                }
            }

            return maxUsedPlusOne
        }

        val intCount = allocateClass(DynamoRegisterClass.INT_GPR, maxIntGprs)
        val fpCount = allocateClass(DynamoRegisterClass.FP_REG, maxFpRegs)
        val objCount = allocateClass(DynamoRegisterClass.OBJ_REF, maxObjRefs)

        return DynamoRegisterAllocation(
            virtualToPhysical = virtualToPhysical,
            virtualToSpillSlot = virtualToSpillSlot,
            registerClasses = registerClasses,
            intervals = intervals,
            intGprCount = intCount,
            fpRegCount = fpCount,
            objRefCount = objCount,
            spillSlotCount = nextSpillSlot
        )
    }
}
