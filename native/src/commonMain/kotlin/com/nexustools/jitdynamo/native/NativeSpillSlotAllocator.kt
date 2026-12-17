package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoLiveInterval
import com.nexustools.jitdynamo.ir.DynamoLivenessAnalyzer
import com.nexustools.jitdynamo.ir.DynamoRegisterAllocation
import com.nexustools.jitdynamo.ir.DynamoRegisterClass

/**
 * Linear-scan register allocator for native machine-code lowering with **spill-slot reuse**
 * and compacted per-register frame-slot assignment across disjoint live intervals.
 */
internal class NativeSpillSlotAllocator(
    val maxIntGprs: Int,
    val maxFpRegs: Int
) {
    class Result(
        val allocation: DynamoRegisterAllocation,
        val frameSlotMap: IntArray,
        val frameRegSlotCount: Int,
        val liveObjRegsByBlock: Array<IntArray>
    )

    fun allocate(
        fn: DynamoFunctionDecl,
        intervals: List<DynamoLiveInterval> = DynamoLivenessAnalyzer().analyze(fn)
    ): Result {
        val virtualToPhysical = LinkedHashMap<Int, Int>()
        val virtualToSpillSlot = LinkedHashMap<Int, Int>()
        val registerClasses = LinkedHashMap<Int, DynamoRegisterClass>()
        for (r in 0 until fn.registerCount) {
            registerClasses[r] = DynamoRegisterClass.fromType(fn.registerTypes[r])
        }

        var nextSpillSlot = 0
        val activeSpills = ArrayList<Pair<DynamoLiveInterval, Int>>()
        val freeSpillSlots = ArrayList<Int>()

        fun expireSpillSlotsBefore(pos: Int) {
            val iter = activeSpills.iterator()
            while (iter.hasNext()) {
                val (oldInterval, slot) = iter.next()
                if (oldInterval.endPos < pos) {
                    iter.remove()
                    var insertIdx = 0
                    while (insertIdx < freeSpillSlots.size && freeSpillSlots[insertIdx] < slot) {
                        insertIdx++
                    }
                    freeSpillSlots.add(insertIdx, slot)
                } else {
                    break
                }
            }
        }

        fun assignSpillSlot(interval: DynamoLiveInterval): Int {
            expireSpillSlotsBefore(interval.startPos)
            val slot = if (freeSpillSlots.isNotEmpty()) {
                freeSpillSlots.removeAt(0)
            } else {
                nextSpillSlot++
            }
            virtualToSpillSlot[interval.virtualReg] = slot
            var insertIdx = 0
            while (insertIdx < activeSpills.size && activeSpills[insertIdx].first.endPos <= interval.endPos) {
                insertIdx++
            }
            activeSpills.add(insertIdx, interval to slot)
            return slot
        }

        val spilledIntervals = ArrayList<DynamoLiveInterval>()

        fun allocateClass(regClass: DynamoRegisterClass, maxPhysical: Int): Int {
            val classIntervals = intervals.filter { it.registerClass == regClass }.sorted()
            val active = ArrayList<DynamoLiveInterval>()
            val freeRegs = ArrayList<Int>(maxPhysical.coerceAtLeast(0))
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
                    spilledIntervals.add(spill)
                    virtualToPhysical[current.virtualReg] = stolenReg
                    insertActiveSorted(current)
                } else {
                    spilledIntervals.add(current)
                }
            }

            return maxUsedPlusOne
        }

        val intCount = allocateClass(DynamoRegisterClass.INT_GPR, maxIntGprs)
        val fpCount = allocateClass(DynamoRegisterClass.FP_REG, maxFpRegs)
        // OBJ_REF intervals remain frame-backed and share disjoint spill slots.
        allocateClass(DynamoRegisterClass.OBJ_REF, 0)

        for (interval in spilledIntervals.sorted()) {
            assignSpillSlot(interval)
        }

        // Assign compacted native frame slots:
        // - Spilled registers (including OBJ_REF) share their reused spill slot directly.
        // - Allocated physical registers (that may flush/reload across trampolines/catch pads)
        //   also reuse disjoint frame slots via interval coloring so frame size stays minimal.
        val frameSlotMap = IntArray(fn.registerCount) { -1 }
        var totalFrameSlots = nextSpillSlot
        for ((vReg, spillSlot) in virtualToSpillSlot) {
            frameSlotMap[vReg] = spillSlot
        }

        val regBackingActive = ArrayList<Pair<DynamoLiveInterval, Int>>()
        val regBackingFree = ArrayList<Int>()
        for (interval in intervals.sorted()) {
            val vReg = interval.virtualReg
            if (frameSlotMap[vReg] >= 0) continue
            val iter = regBackingActive.iterator()
            while (iter.hasNext()) {
                val (oldInterval, slot) = iter.next()
                if (oldInterval.endPos < interval.startPos) {
                    iter.remove()
                    var idx = 0
                    while (idx < regBackingFree.size && regBackingFree[idx] < slot) idx++
                    regBackingFree.add(idx, slot)
                } else {
                    break
                }
            }
            val slot = if (regBackingFree.isNotEmpty()) {
                regBackingFree.removeAt(0)
            } else {
                totalFrameSlots++
            }
            frameSlotMap[vReg] = slot
            var insertIdx = 0
            while (insertIdx < regBackingActive.size && regBackingActive[insertIdx].first.endPos <= interval.endPos) {
                insertIdx++
            }
            regBackingActive.add(insertIdx, interval to slot)
        }

        // Any dead/unreferenced virtual register gets slot 0 (or dedicated fallback if no slots exist).
        for (r in 0 until fn.registerCount) {
            if (frameSlotMap[r] < 0) {
                frameSlotMap[r] = totalFrameSlots++
            }
        }

        // Compute live OBJ_REF virtual registers at the start of every basic block
        // for bounded back-edge object-handle watermark compaction.
        val blockStart = IntArray(fn.blocks.size)
        var cursor = 0
        for (b in fn.blocks.indices) {
            blockStart[b] = cursor
            cursor += fn.blocks[b].instructions.size
        }
        val liveObjRegsByBlock = Array(fn.blocks.size) { b ->
            val pos = blockStart[b]
            val liveList = ArrayList<Int>()
            for (interval in intervals) {
                if (interval.registerClass == DynamoRegisterClass.OBJ_REF &&
                    interval.startPos <= pos && pos <= interval.endPos
                ) {
                    liveList.add(interval.virtualReg)
                }
            }
            liveList.toIntArray()
        }

        val allocation = DynamoRegisterAllocation(
            virtualToPhysical = virtualToPhysical,
            virtualToSpillSlot = virtualToSpillSlot,
            registerClasses = registerClasses,
            intervals = intervals,
            intGprCount = intCount,
            fpRegCount = fpCount,
            objRefCount = 0,
            spillSlotCount = nextSpillSlot
        )

        return Result(
            allocation = allocation,
            frameSlotMap = frameSlotMap,
            frameRegSlotCount = totalFrameSlots,
            liveObjRegsByBlock = liveObjRegsByBlock
        )
    }
}
