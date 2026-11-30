package com.nexustools.jitdynamo.ir

/**
 * Backward iterative CFG dataflow liveness analyzer producing [DynamoLiveInterval]s across loops and try-regions.
 */
class DynamoLivenessAnalyzer {
    fun analyze(fn: DynamoFunctionDecl): List<DynamoLiveInterval> {
        if (fn.blocks.isEmpty() || fn.registerCount == 0) return emptyList()

        val blockCount = fn.blocks.size
        val blockStart = IntArray(blockCount)
        val blockEnd = IntArray(blockCount)
        var cursor = 0
        for (b in fn.blocks.indices) {
            val size = fn.blocks[b].instructions.size
            blockStart[b] = cursor
            blockEnd[b] = if (size > 0) cursor + size - 1 else cursor
            cursor += size
        }

        val (liveIn, liveOut) = computeBlockLivenessInternal(fn)

        val minStart = IntArray(fn.registerCount) { Int.MAX_VALUE }
        val maxEnd = IntArray(fn.registerCount) { Int.MIN_VALUE }

        fun record(reg: Int, pos: Int) {
            if (reg !in 0 until fn.registerCount) return
            if (pos < minStart[reg]) minStart[reg] = pos
            if (pos > maxEnd[reg]) maxEnd[reg] = pos
        }

        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            val start = blockStart[b]
            val end = blockEnd[b]
            for (r in liveIn[b]) record(r, start)
            for (r in liveOut[b]) record(r, end)

            for (i in block.instructions.indices) {
                val pos = start + i
                val instr = block.instructions[i]
                for (r in instr.readRegisters()) record(r, pos)
                for (r in instr.writtenRegisters()) record(r, pos)
            }
        }

        for (region in fn.tryRegions) {
            if (region.catchReg >= 0 && region.catchBlock in fn.blocks.indices) {
                record(region.catchReg, blockStart[region.catchBlock])
            }
        }

        return buildList {
            for (r in 0 until fn.registerCount) {
                if (minStart[r] <= maxEnd[r]) {
                    add(
                        DynamoLiveInterval(
                            virtualReg = r,
                            registerClass = DynamoRegisterClass.fromType(fn.registerTypes[r]),
                            startPos = minStart[r],
                            endPos = maxEnd[r]
                        )
                    )
                }
            }
        }.sorted()
    }

    fun computeBlockLiveIn(fn: DynamoFunctionDecl): List<Set<Int>> =
        computeBlockLivenessInternal(fn).first.map { it.toSet() }

    fun computeBlockLiveOut(fn: DynamoFunctionDecl): List<Set<Int>> =
        computeBlockLivenessInternal(fn).second.map { it.toSet() }

    private fun computeBlockLivenessInternal(fn: DynamoFunctionDecl): Pair<Array<HashSet<Int>>, Array<HashSet<Int>>> {
        val blockCount = fn.blocks.size
        val useSets = Array(blockCount) { HashSet<Int>() }
        val defSets = Array(blockCount) { HashSet<Int>() }
        val successors = Array(blockCount) { ArrayList<Int>() }

        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            val use = useSets[b]
            val def = defSets[b]

            for (region in fn.tryRegions) {
                if (region.catchReg >= 0 && b == region.catchBlock) {
                    def.add(region.catchReg)
                }
            }

            for (instr in block.instructions) {
                for (r in instr.readRegisters()) {
                    if (r !in def) {
                        use.add(r)
                    }
                }
                for (r in instr.writtenRegisters()) {
                    def.add(r)
                }
            }

            val succ = successors[b]
            for (s in block.successorIds()) {
                if (s in 0 until blockCount && s !in succ) {
                    succ.add(s)
                }
            }
            for (region in fn.tryRegions) {
                if (b in region.tryStartBlock..region.tryEndBlock) {
                    if (region.catchBlock in 0 until blockCount && region.catchBlock !in succ) {
                        succ.add(region.catchBlock)
                    }
                    if (region.finallyBlock in 0 until blockCount && region.finallyBlock !in succ) {
                        succ.add(region.finallyBlock)
                    }
                }
            }
        }

        val liveIn = Array(blockCount) { HashSet<Int>() }
        val liveOut = Array(blockCount) { HashSet<Int>() }

        var changed = true
        while (changed) {
            changed = false
            for (b in blockCount - 1 downTo 0) {
                val newOut = HashSet<Int>()
                for (s in successors[b]) {
                    newOut.addAll(liveIn[s])
                }
                val newIn = HashSet<Int>(useSets[b])
                for (r in newOut) {
                    if (r !in defSets[b]) {
                        newIn.add(r)
                    }
                }
                if (newOut != liveOut[b] || newIn != liveIn[b]) {
                    liveOut[b] = newOut
                    liveIn[b] = newIn
                    changed = true
                }
            }
        }

        return liveIn to liveOut
    }
}
