package com.nexustools.jitdynamo.ir

/**
 * Backward iterative CFG dataflow liveness analyzer producing [DynamoLiveInterval]s across loops and try-regions.
 */
class DynamoLivenessAnalyzer {
    fun analyze(fn: DynamoFunctionDecl): List<DynamoLiveInterval> {
        if (fn.blocks.isEmpty() || fn.registerCount == 0) return emptyList()

        val blockCount = fn.blocks.size
        val regCount = fn.registerCount
        val blockStart = IntArray(blockCount)
        val blockEnd = IntArray(blockCount)
        var cursor = 0
        for (b in fn.blocks.indices) {
            val size = fn.blocks[b].instructions.size
            blockStart[b] = cursor
            blockEnd[b] = if (size > 0) cursor + size - 1 else cursor
            cursor += size
        }

        val (liveIn, liveOut) = computeBlockLivenessBitsets(fn)

        val minStart = IntArray(regCount) { Int.MAX_VALUE }
        val maxEnd = IntArray(regCount) { Int.MIN_VALUE }

        fun record(reg: Int, pos: Int) {
            if (reg !in 0 until regCount) return
            if (pos < minStart[reg]) minStart[reg] = pos
            if (pos > maxEnd[reg]) maxEnd[reg] = pos
        }

        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            val start = blockStart[b]
            val end = blockEnd[b]
            forEachBit(liveIn[b]) { r -> record(r, start) }
            forEachBit(liveOut[b]) { r -> record(r, end) }

            for (i in block.instructions.indices) {
                val pos = start + i
                val instr = block.instructions[i]
                instr.forEachReadReg { r -> record(r, pos) }
                if (instr.dst >= 0) record(instr.dst, pos)
            }
        }

        for (region in fn.tryRegions) {
            if (region.catchReg >= 0 && region.catchBlock in fn.blocks.indices) {
                record(region.catchReg, blockStart[region.catchBlock])
            }
        }

        return buildList {
            for (r in 0 until regCount) {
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
        computeBlockLivenessBitsets(fn).first.map { bitsetToSet(it) }

    fun computeBlockLiveOut(fn: DynamoFunctionDecl): List<Set<Int>> =
        computeBlockLivenessBitsets(fn).second.map { bitsetToSet(it) }

    internal fun computeBlockLivenessBitsets(fn: DynamoFunctionDecl): Pair<Array<LongArray>, Array<LongArray>> {
        val blockCount = fn.blocks.size
        val regCount = fn.registerCount
        val words = (regCount + 63) ushr 6
        if (blockCount == 0 || words == 0) {
            return Array(blockCount) { LongArray(0) } to Array(blockCount) { LongArray(0) }
        }

        val useSets = Array(blockCount) { LongArray(words) }
        val defSets = Array(blockCount) { LongArray(words) }
        val successors = Array(blockCount) { ArrayList<Int>(4) }

        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            val use = useSets[b]
            val def = defSets[b]

            for (region in fn.tryRegions) {
                val cReg = region.catchReg
                if (cReg in 0 until regCount && b == region.catchBlock) {
                    setBit(def, cReg)
                }
            }

            for (instr in block.instructions) {
                instr.forEachReadReg { r ->
                    if (r in 0 until regCount && !testBit(def, r)) {
                        setBit(use, r)
                    }
                }
                val dst = instr.dst
                if (dst in 0 until regCount) {
                    setBit(def, dst)
                }
            }

            val succ = successors[b]
            block.terminatorOrNull()?.forEachSuccessor { s ->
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

        val liveIn = Array(blockCount) { LongArray(words) }
        val liveOut = Array(blockCount) { LongArray(words) }
        val scratchOut = LongArray(words)
        val scratchIn = LongArray(words)

        var changed = true
        while (changed) {
            changed = false
            for (b in blockCount - 1 downTo 0) {
                scratchOut.fill(0L)
                for (s in successors[b]) {
                    val sIn = liveIn[s]
                    for (w in 0 until words) {
                        scratchOut[w] = scratchOut[w] or sIn[w]
                    }
                }
                val useB = useSets[b]
                val defB = defSets[b]
                for (w in 0 until words) {
                    scratchIn[w] = useB[w] or (scratchOut[w] and defB[w].inv())
                }
                val curOut = liveOut[b]
                val curIn = liveIn[b]
                var diff = false
                for (w in 0 until words) {
                    if (scratchOut[w] != curOut[w] || scratchIn[w] != curIn[w]) {
                        diff = true
                        break
                    }
                }
                if (diff) {
                    scratchOut.copyInto(curOut)
                    scratchIn.copyInto(curIn)
                    changed = true
                }
            }
        }

        return liveIn to liveOut
    }

    private fun bitsetToSet(bitset: LongArray): Set<Int> {
        if (bitset.isEmpty()) return emptySet()
        val out = HashSet<Int>()
        forEachBit(bitset) { out.add(it) }
        return out
    }

    private inline fun forEachBit(bitset: LongArray, action: (Int) -> Unit) {
        for (w in bitset.indices) {
            var word = bitset[w]
            val base = w shl 6
            while (word != 0L) {
                val bit = word.countTrailingZeroBits()
                action(base + bit)
                word = word and (word - 1L)
            }
        }
    }

    private fun setBit(bitset: LongArray, index: Int) {
        bitset[index ushr 6] = bitset[index ushr 6] or (1L shl (index and 63))
    }

    private fun testBit(bitset: LongArray, index: Int): Boolean =
        (bitset[index ushr 6] and (1L shl (index and 63))) != 0L
}
